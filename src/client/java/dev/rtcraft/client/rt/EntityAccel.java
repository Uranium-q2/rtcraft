package dev.rtcraft.client.rt;

import static dev.rtcraft.client.rt.VkMem.check;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK10.*;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import dev.rtcraft.client.RTCraftClient;
import dev.rtcraft.client.mixin.RenderSetupAccessor;
import dev.rtcraft.client.mixin.RenderTypeAccessor;
import dev.rtcraft.client.mixin.TextureBindingAccessor;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.UvMapping;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

/**
 * Mobs, players (the local one too) and other entities for the rays. Every frame the entities around the camera are
 * submitted to a collector that keeps the quads of their models, armour and held items instead of drawing them, so any
 * entity works, modded ones included. The quads go into one BLAS and a small TLAS of their own; their textures are
 * copied into one atlas image, for the cut-out test and for the colours in reflections.
 */
final class EntityAccel implements AutoCloseable {
	private static final double RANGE = 48.0;
	private static final int MAX_ENTITIES = 64;
	private static final int MAX_QUADS = 16384;
	/** uints per quad in the data buffer: 4 texture corners (1/16 texel), tint, light, normal, flags (1: the local player, 2: not drawn, as in first person). */
	private static final int QUAD_WORDS = 8;
	private static final int ATLAS = 2048;
	private static final long SCRATCH_ALIGN = 256;

	private record Region(int x, int y, int w, int h) {}

	private record RegionKey(GpuTexture texture, int x, int y, int w, int h) {}

	private record Copy(GpuTexture texture, int sx, int sy, Region to) {}

	/** Where in a texture a draw's coordinates live: its atlas region, and the part of the texture that region shows. */
	private record Skin(Region region, float u0, float v0, float u1, float v1) {}

	private static final Region WHITE = new Region(1, 1, 2, 2);
	private static final Skin PLAIN = new Skin(WHITE, 0f, 0f, 1f, 1f);
	private static final Object NO_TEXTURE = new Object();
	private static final String[] EFFECTS = {"glint", "eyes", "outline", "energy", "swirl", "crumbling", "beam", "shadow"};

	private final VkDevice dev;
	private final GpuAlloc alloc;
	private final GpuAlloc.Img atlas;
	private boolean atlasFresh = true;
	private final GpuAlloc.Buf indices;
	private GpuAlloc.Buf quadData, vertexData, instance;
	private GpuAlloc.Buf blasBuf, tlasBuf, scratch;
	private long blas, tlas, blasAddress;
	private int capacity;

	private float[] pos = new float[12 * 1024];
	private int[] data = new int[QUAD_WORDS * 1024];
	private int quads;
	private boolean localPlayer, firstPerson;

	private final Map<RegionKey, Region> regions = new HashMap<>();
	private final List<Copy> copies = new ArrayList<>();
	private int shelfX = 8, shelfY, shelfH = 8;
	private boolean atlasFull;
	private final IdentityHashMap<RenderType, Object> textureOf = new IdentityHashMap<>();
	private final Set<EntityType<?>> broken = new HashSet<>();
	private static volatile boolean resourcesReloaded;

	EntityAccel(VkDevice dev, GpuAlloc alloc) {
		this.dev = dev;
		this.alloc = alloc;
		this.atlas = alloc.createImage(ATLAS, ATLAS, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
		this.indices = alloc.create(MAX_QUADS * 24L, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, GpuAlloc.Kind.UPLOAD, 16);
		int[] t = {0, 1, 2, 0, 2, 3};
		for (int q = 0; q < MAX_QUADS; q++) {
			for (int i = 0; i < 6; i++) MemoryUtil.memPutInt(this.indices.mapped + (q * 6L + i) * 4L, q * 4 + t[i]);
		}
		this.indices.flush();
	}

	/** A resource reload may have changed textures in place. */
	static void resourcesReloaded() {
		resourcesReloaded = true;
	}

	// ------------------------------------------------------------------ capture

	/** Collects the entities around the camera, positions relative to it. Render thread, before the level is drawn. */
	void capture(EntityRenderDispatcher dispatcher, CameraRenderState camera) {
		this.quads = 0;
		if (resourcesReloaded || this.atlasFull) {
			resourcesReloaded = false;
			this.atlasFull = false;
			this.regions.clear();
			this.copies.clear();
			this.textureOf.clear();
			this.shelfX = this.shelfH = 8;
			this.shelfY = 0;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null || mc.player == null) return;
		List<Entity> near = new ArrayList<>();
		for (Entity e : mc.level.entitiesForRendering()) {
			if (!e.isSpectator() && !this.broken.contains(e.getType()) && e.distanceToSqr(camera.pos) < RANGE * RANGE) near.add(e);
		}
		if (near.size() > MAX_ENTITIES) {
			near.sort(Comparator.comparingDouble(e -> e.distanceToSqr(camera.pos)));
			near = near.subList(0, MAX_ENTITIES);
		}
		PoseStack pose = new PoseStack();
		Collector collector = new Collector();
		this.firstPerson = mc.options.getCameraType().isFirstPerson();
		for (Entity e : near) {
			int before = this.quads;
			this.localPlayer = e == mc.player;
			try {
				float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(!mc.level.tickRateManager().isEntityFrozen(e));
				EntityRenderState state = dispatcher.extractEntity(e, partial);
				dispatcher.submit(state, camera, state.x - camera.pos.x, state.y - camera.pos.y, state.z - camera.pos.z, pose, collector);
			} catch (Throwable t) {
				// a modded renderer that cannot be recorded: leave that kind of entity out
				this.broken.add(e.getType());
				this.quads = before;
				pose = new PoseStack();
				RTCraftClient.LOG.warn("RTCraft: {} is left out of the ray tracing", e.getType(), t);
			}
			if (this.quads >= MAX_QUADS) break;
		}
	}

	private void putQuad(float[] p, float[] uv, Skin skin, int tint, int light, float nx, float ny, float nz) {
		if (this.quads >= MAX_QUADS || (tint >>> 24) < 64) return;
		if ((this.quads + 1) * 12 > this.pos.length) {
			this.pos = Arrays.copyOf(this.pos, this.pos.length * 2);
			this.data = Arrays.copyOf(this.data, this.data.length * 2);
		}
		System.arraycopy(p, 0, this.pos, this.quads * 12, 12);
		int o = this.quads * QUAD_WORDS;
		Region r = skin.region;
		for (int i = 0; i < 4; i++) {
			float u = Math.clamp((uv[i * 2] - skin.u0) / (skin.u1 - skin.u0), 0f, 1f);
			float v = Math.clamp((uv[i * 2 + 1] - skin.v0) / (skin.v1 - skin.v0), 0f, 1f);
			this.data[o + i] = Math.round((r.x + u * r.w) * 16f) | Math.round((r.y + v * r.h) * 16f) << 16;
		}
		this.data[o + 4] = tint;
		this.data[o + 5] = (light >> 4 & 15) | (light >> 20 & 15) << 8;
		float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
		if (len < 1e-6f) len = 1f;
		this.data[o + 6] = unorm(nx / len) | unorm(ny / len) << 8 | unorm(nz / len) << 16;
		this.data[o + 7] = this.localPlayer ? (this.firstPerson ? 3 : 1) : 0;
		this.quads++;
	}

	private static int unorm(float f) {
		return Math.round((f * 0.5f + 0.5f) * 255f) & 255;
	}

	/** The part x, y, w, h of a texture in the atlas image; plain white when it cannot be copied. */
	private Region region(GpuTexture texture, int x, int y, int w, int h) {
		if (w <= 0 || h <= 0 || w > 512 || h > 512 || (texture.usage() & GpuTexture.USAGE_COPY_SRC) == 0
			|| !(texture instanceof VulkanGpuTexture) || !texture.getFormat().toString().equals("RGBA8_UNORM")) return WHITE;
		RegionKey key = new RegionKey(texture, x, y, w, h);
		Region r = this.regions.get(key);
		if (r != null) return r;
		if (this.shelfX + w > ATLAS) {
			this.shelfY += this.shelfH;
			this.shelfX = this.shelfH = 0;
		}
		if (this.shelfY + h > ATLAS) {
			this.atlasFull = true; // starts over with the next frame
			return WHITE;
		}
		r = new Region(this.shelfX, this.shelfY, w, h);
		this.shelfX += w;
		this.shelfH = Math.max(this.shelfH, h);
		this.regions.put(key, r);
		this.copies.add(new Copy(texture, x, y, r));
		return r;
	}

	private static GpuTexture texture(Identifier id) {
		return Minecraft.getInstance().getTextureManager().getTexture(id).textureView().texture();
	}

	private Skin spriteSkin(TextureAtlasSprite s, boolean localUv) {
		GpuTexture t = texture(s.atlasLocation());
		Region r = region(t, Math.round(s.getU0() * t.getWidth(0)), Math.round(s.getV0() * t.getHeight(0)), s.contents().width(), s.contents().height());
		return localUv ? new Skin(r, 0f, 0f, 1f, 1f) : new Skin(r, s.getU0(), s.getV0(), s.getU1(), s.getV1());
	}

	private static Object findTexture(RenderType type) {
		RenderTypeAccessor access = (RenderTypeAccessor) type;
		for (String effect : EFFECTS) if (access.rtcraft$name().contains(effect)) return NO_TEXTURE;
		Object binding = ((RenderSetupAccessor) (Object) access.rtcraft$state()).rtcraft$textures().get("Sampler0");
		return binding == null ? NO_TEXTURE : ((TextureBindingAccessor) binding).rtcraft$location();
	}

	/** The texture a model is drawn with, or null when that layer is only an effect (glint, glowing eyes, outline). */
	private Skin skin(RenderType type, UvMapping mapping) {
		Object t = this.textureOf.computeIfAbsent(type, EntityAccel::findTexture);
		if (t == NO_TEXTURE) return null;
		if (mapping instanceof TextureAtlasSprite s) return spriteSkin(s, true);
		if (mapping != null) return PLAIN;
		GpuTexture tex = texture((Identifier) t);
		return new Skin(region(tex, 0, 0, tex.getWidth(0), tex.getHeight(0)), 0f, 0f, 1f, 1f);
	}

	/** Takes what the game's renderers submit; only solid geometry is kept. */
	private final class Collector implements SubmitNodeCollector {
		private final Quads out = new Quads();
		private final float[] p = new float[12], uv = new float[8];

		@Override
		public OrderedSubmitNodeCollector order(int order) {
			return this;
		}

		@Override
		public <S> void submitModel(Model<? super S> model, S state, PoseStack pose, RenderType type, int light, int overlay, int tint,
				UvMapping mapping, int outline) {
			Skin skin = skin(type, mapping);
			if (skin == null) return;
			model.setupAnim(state);
			this.out.begin(skin);
			model.renderToBuffer(pose, this.out, light, overlay, tint);
			this.out.end();
		}

		@Override
		public void submitItem(PoseStack pose, net.minecraft.world.item.ItemDisplayContext context, int light, int overlay, int outline, int[] tints,
				net.minecraft.client.resources.model.geometry.ItemQuads quads, net.minecraft.client.renderer.item.ItemStackRenderState.FoilType foil) {
			for (BakedQuad q : quads.all()) baked(pose, q, tints, light);
		}

		@Override
		public void submitBlockModel(PoseStack pose, RenderType type, List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart> parts,
				int[] tints, int light, int overlay, int outline) {
			for (var part : parts) {
				for (BakedQuad q : part.getQuads(null)) baked(pose, q, tints, light);
				for (Direction d : Direction.values()) for (BakedQuad q : part.getQuads(d)) baked(pose, q, tints, light);
			}
		}

		private void baked(PoseStack pose, BakedQuad q, int[] tints, int light) {
			Matrix4f m = pose.last().pose();
			Vector3f v = new Vector3f();
			for (int i = 0; i < 4; i++) {
				Vector3fc c = q.position(i);
				m.transformPosition(c, v);
				this.p[i * 3] = v.x;
				this.p[i * 3 + 1] = v.y;
				this.p[i * 3 + 2] = v.z;
				long packed = q.packedUV(i);
				this.uv[i * 2] = net.minecraft.client.model.geom.builders.UVPair.unpackU(packed);
				this.uv[i * 2 + 1] = net.minecraft.client.model.geom.builders.UVPair.unpackV(packed);
			}
			int t = q.materialInfo().tintIndex();
			Vector3f n = pose.last().transformNormal(q.direction().getUnitVec3f(), new Vector3f());
			putQuad(this.p, this.uv, spriteSkin(q.materialInfo().sprite(), false),
				t >= 0 && t < tints.length ? tints[t] | 0xFF000000 : -1, light, n.x, n.y, n.z);
		}

		// not solid things: no part in the ray tracing
		@Override public void submitShadow(PoseStack pose, float radius, List<EntityRenderState.ShadowPiece> pieces) {}
		@Override public void submitNameTag(PoseStack pose, net.minecraft.world.phys.Vec3 at, int offset, net.minecraft.network.chat.Component name,
			boolean seeThrough, int light, CameraRenderState camera) {}
		@Override public void submitText(PoseStack pose, float x, float y, net.minecraft.util.FormattedCharSequence s, boolean shadow,
			Font.DisplayMode mode, int light, int color, int background, int outline) {}
		@Override public void submitTextBackground(PoseStack pose, float x0, float y0, float x1, float y1, int color, Font.DisplayMode mode, int light) {}
		@Override public void submitFlame(PoseStack pose, EntityRenderState state, org.joml.Quaternionf rotation) {}
		@Override public void submitLeash(PoseStack pose, EntityRenderState.LeashState state) {}
		@Override public <S> void submitCrumblingOverlay(Model<? super S> model, S state, PoseStack pose, RenderType type, int light, int overlay,
			int tint, net.minecraft.client.renderer.feature.ModelFeatureRenderer.CrumblingOverlay crumbling) {}
		@Override public void submitMovingBlock(PoseStack pose, net.minecraft.client.renderer.block.MovingBlockRenderState state, int outline) {}
		@Override public void submitBreakingBlockModel(PoseStack pose, List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart> parts,
			int progress, boolean translucent) {}
		@Override public void submitShapeOutline(PoseStack pose, net.minecraft.world.phys.shapes.VoxelShape shape, RenderType type, int color,
			float width, boolean afterTerrain) {}
		@Override public void submitCustomGeometry(PoseStack pose, RenderType type, CustomGeometryRenderer renderer) {}
		@Override public void submitQuadParticleGroup(net.minecraft.client.renderer.state.level.QuadParticleRenderState particles) {}
		@Override public void submitGizmoPrimitives(net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives.Group group, CameraRenderState camera,
			boolean onTop) {}
	}

	/** Groups the vertices a model writes into quads. */
	private final class Quads implements VertexConsumer {
		private final float[] p = new float[12], uv = new float[8];
		private int n, tint, light;
		private float nx, ny, nz;
		private Skin skin = PLAIN;

		void begin(Skin s) {
			this.skin = s;
			this.n = 0;
			this.tint = -1;
			this.light = 0;
		}

		void end() {
			if (this.n == 4) putQuad(this.p, this.uv, this.skin, this.tint, this.light, this.nx, this.ny, this.nz);
			this.n = 0;
		}

		@Override
		public VertexConsumer addVertex(float x, float y, float z) {
			if (this.n == 4) end();
			this.p[this.n * 3] = x;
			this.p[this.n * 3 + 1] = y;
			this.p[this.n * 3 + 2] = z;
			this.n++;
			return this;
		}

		@Override
		public VertexConsumer setUv(float u, float v) {
			this.uv[(this.n - 1) * 2] = u;
			this.uv[(this.n - 1) * 2 + 1] = v;
			return this;
		}

		@Override
		public VertexConsumer setColor(int color) {
			this.tint = color;
			return this;
		}

		@Override
		public VertexConsumer setColor(int r, int g, int b, int a) {
			this.tint = a << 24 | r << 16 | g << 8 | b;
			return this;
		}

		@Override
		public VertexConsumer setUv2(int u, int v) {
			this.light = u | v << 16;
			return this;
		}

		@Override
		public VertexConsumer setNormal(float x, float y, float z) {
			this.nx = x;
			this.ny = y;
			this.nz = z;
			return this;
		}

		@Override public VertexConsumer setUv1(int u, int v) { return this; }
		@Override public VertexConsumer setUv3(float u, float v) { return this; }
		@Override public VertexConsumer setLineWidth(float width) { return this; }
	}

	// ------------------------------------------------------------------ GPU side

	long tlas() {
		return this.tlas;
	}

	long quadBuffer() {
		return this.quadData.buffer;
	}

	long atlasView() {
		return this.atlas.view;
	}

	/** Uploads this frame's quads and makes sure the acceleration structures exist. cx, cy, cz: the camera in TLAS space. */
	void prepare(MemoryStack stack, float cx, float cy, float cz) {
		if (this.quads == 0) { // an empty scene still needs a valid TLAS: one quad out of every ray's reach
			float f = 1e5f, g = f + 1f;
			putQuad(new float[] {f, f, f, f, f, g, g, f, g, g, f, f}, new float[8], PLAIN, -1, 0, 0f, 1f, 0f);
		}
		int n = this.quads;
		if (n > this.capacity) createStructures(stack, Math.min(MAX_QUADS, Math.max(1024, Integer.highestOneBit(n) * 2)));
		for (GpuAlloc.Buf old : new GpuAlloc.Buf[] {this.vertexData, this.quadData, this.instance}) {
			if (old != null) RtContext.defer(old::free);
		}
		this.vertexData = this.alloc.create(n * 48L, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, GpuAlloc.Kind.UPLOAD, 16);
		MemoryUtil.memFloatBuffer(this.vertexData.mapped, n * 12).put(this.pos, 0, n * 12);
		this.vertexData.flush();
		this.quadData = this.alloc.create(n * QUAD_WORDS * 4L, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.UPLOAD, 16);
		MemoryUtil.memIntBuffer(this.quadData.mapped, n * QUAD_WORDS).put(this.data, 0, n * QUAD_WORDS);
		this.quadData.flush();
		this.instance = this.alloc.create(VkAccelerationStructureInstanceKHR.SIZEOF,
			VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, GpuAlloc.Kind.UPLOAD, 16);
		float[] m = {1f, 0f, 0f, cx, 0f, 1f, 0f, cy, 0f, 0f, 1f, cz};
		for (int i = 0; i < 12; i++) MemoryUtil.memPutFloat(this.instance.mapped + VkAccelerationStructureInstanceKHR.TRANSFORM + i * 4L, m[i]);
		VkAccelerationStructureInstanceKHR.create(this.instance.mapped)
			.instanceCustomIndex(0).mask(0xFF).instanceShaderBindingTableRecordOffset(0)
			.flags(VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR).accelerationStructureReference(this.blasAddress);
		this.instance.flush();
	}

	/** Copies new textures and builds both structures. The caller orders this after the game's work and before the traces. */
	void record(MemoryStack stack, VkCommandBuffer cb) {
		int n = this.quads;
		if (this.atlasFresh) {
			VkImageMemoryBarrier.Buffer ib = VkImageMemoryBarrier.calloc(1, stack);
			ib.get(0).sType$Default().dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
				.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(this.atlas.image);
			ib.get(0).subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
			vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, ib);
			VkClearColorValue white = VkClearColorValue.calloc(stack).float32(0, 1f).float32(1, 1f).float32(2, 1f).float32(3, 1f);
			VkImageSubresourceRange all = VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
			vkCmdClearColorImage(cb, this.atlas.image, VK_IMAGE_LAYOUT_GENERAL, white, all);
			barrier(stack, cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
			this.atlasFresh = false;
		}
		for (Copy c : this.copies) {
			if (c.texture.isClosed()) continue;
			try (MemoryStack s = stack.push()) {
				VkImageCopy.Buffer r = VkImageCopy.calloc(1, s);
				r.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
				r.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
				r.srcOffset().set(c.sx, c.sy, 0);
				r.dstOffset().set(c.to.x, c.to.y, 0);
				r.extent().set(c.to.w, c.to.h, 1);
				vkCmdCopyImage(cb, ((VulkanGpuTexture) c.texture).vkImage(), VK_IMAGE_LAYOUT_GENERAL, this.atlas.image, VK_IMAGE_LAYOUT_GENERAL, r);
			}
		}
		this.copies.clear();

		VkAccelerationStructureBuildGeometryInfoKHR.Buffer bi = blasInfo(stack, n * 4 - 1, this.vertexData.address);
		bi.dstAccelerationStructure(this.blas);
		long sc = (this.scratch.address + SCRATCH_ALIGN - 1) / SCRATCH_ALIGN * SCRATCH_ALIGN;
		bi.scratchData().deviceAddress(sc);
		vkCmdBuildAccelerationStructuresKHR(cb, bi, stack.pointers(VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack).primitiveCount(n * 2).address()));
		barrier(stack, cb, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
			VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR);
		VkAccelerationStructureBuildGeometryInfoKHR.Buffer ti = tlasInfo(stack, this.instance.address);
		ti.dstAccelerationStructure(this.tlas);
		ti.scratchData().deviceAddress(sc);
		vkCmdBuildAccelerationStructuresKHR(cb, ti, stack.pointers(VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack).primitiveCount(1).address()));
		barrier(stack, cb, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR | VK_PIPELINE_STAGE_TRANSFER_BIT,
			VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR | VK_ACCESS_TRANSFER_WRITE_BIT,
			VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_SHADER_READ_BIT);
	}

	private VkAccelerationStructureBuildGeometryInfoKHR.Buffer blasInfo(MemoryStack stack, int maxVertex, long vertices) {
		VkAccelerationStructureGeometryKHR.Buffer geom = VkAccelerationStructureGeometryKHR.calloc(1, stack);
		geom.sType$Default().geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR).flags(VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR);
		VkAccelerationStructureGeometryTrianglesDataKHR tri = geom.geometry().triangles();
		tri.sType$Default().vertexFormat(VK_FORMAT_R32G32B32_SFLOAT).vertexStride(12).maxVertex(maxVertex).indexType(VK_INDEX_TYPE_UINT32);
		tri.vertexData().deviceAddress(vertices);
		tri.indexData().deviceAddress(this.indices.address);
		return buildInfo(stack, VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, geom);
	}

	private static VkAccelerationStructureBuildGeometryInfoKHR.Buffer tlasInfo(MemoryStack stack, long instances) {
		VkAccelerationStructureGeometryKHR.Buffer geom = VkAccelerationStructureGeometryKHR.calloc(1, stack);
		geom.sType$Default().geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR);
		geom.geometry().instances().sType$Default().arrayOfPointers(false).data().deviceAddress(instances);
		return buildInfo(stack, VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR, geom);
	}

	private static VkAccelerationStructureBuildGeometryInfoKHR.Buffer buildInfo(MemoryStack stack, int type, VkAccelerationStructureGeometryKHR.Buffer geom) {
		VkAccelerationStructureBuildGeometryInfoKHR.Buffer info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
		info.sType$Default().type(type).flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR)
			.mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).geometryCount(1).pGeometries(geom);
		return info;
	}

	private void createStructures(MemoryStack stack, int quadCapacity) {
		releaseStructures();
		this.capacity = quadCapacity;
		VkAccelerationStructureBuildSizesInfoKHR bs = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
		vkGetAccelerationStructureBuildSizesKHR(this.dev, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
			blasInfo(stack, quadCapacity * 4 - 1, 0L).get(0), stack.ints(quadCapacity * 2), bs);
		VkAccelerationStructureBuildSizesInfoKHR ts = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
		vkGetAccelerationStructureBuildSizesKHR(this.dev, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, tlasInfo(stack, 0L).get(0), stack.ints(1), ts);
		this.blasBuf = this.alloc.create(bs.accelerationStructureSize(), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, GpuAlloc.Kind.DEVICE, 256);
		this.tlasBuf = this.alloc.create(ts.accelerationStructureSize(), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, GpuAlloc.Kind.DEVICE, 256);
		this.scratch = this.alloc.create(Math.max(bs.buildScratchSize(), ts.buildScratchSize()) + SCRATCH_ALIGN,
			VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.DEVICE, SCRATCH_ALIGN);
		this.blas = createAs(stack, this.blasBuf, bs.accelerationStructureSize(), VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
		this.tlas = createAs(stack, this.tlasBuf, ts.accelerationStructureSize(), VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR);
		this.blasAddress = vkGetAccelerationStructureDeviceAddressKHR(this.dev,
			VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack).sType$Default().accelerationStructure(this.blas));
	}

	private long createAs(MemoryStack stack, GpuAlloc.Buf storage, long size, int type) {
		LongBuffer lb = stack.mallocLong(1);
		check(vkCreateAccelerationStructureKHR(this.dev, VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
			.buffer(storage.buffer).size(size).type(type), null, lb), "entity acceleration structure");
		return lb.get(0);
	}

	private void releaseStructures() {
		if (this.blas == 0) return;
		VkDevice d = this.dev;
		long b = this.blas, t = this.tlas;
		GpuAlloc.Buf[] bufs = {this.blasBuf, this.tlasBuf, this.scratch};
		RtContext.defer(() -> {
			vkDestroyAccelerationStructureKHR(d, t, null);
			vkDestroyAccelerationStructureKHR(d, b, null);
			for (GpuAlloc.Buf buf : bufs) buf.free();
		});
		this.blas = this.tlas = 0;
	}

	private static void barrier(MemoryStack stack, VkCommandBuffer cb, int srcStage, int srcAccess, int dstStage, int dstAccess) {
		VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, stack).sType$Default().srcAccessMask(srcAccess).dstAccessMask(dstAccess);
		vkCmdPipelineBarrier(cb, srcStage, dstStage, 0, mb, null, null);
	}

	/** The device is idle by now. */
	@Override
	public void close() {
		if (this.blas != 0) {
			vkDestroyAccelerationStructureKHR(this.dev, this.tlas, null);
			vkDestroyAccelerationStructureKHR(this.dev, this.blas, null);
			for (GpuAlloc.Buf b : new GpuAlloc.Buf[] {this.blasBuf, this.tlasBuf, this.scratch}) b.free();
		}
		for (GpuAlloc.Buf b : new GpuAlloc.Buf[] {this.vertexData, this.quadData, this.instance, this.indices}) if (b != null) b.free();
		this.atlas.free();
	}
}
