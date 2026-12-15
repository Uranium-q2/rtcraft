package dev.rtcraft.client.rt;

import com.mojang.blaze3d.platform.NativeImage;
import dev.rtcraft.client.mixin.SpriteContentsAccessor;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

/**
 * What a block looks like to the rays, worked out from its state and its baked model instead of a list of known
 * blocks, so blocks added by other mods are traced like the game's own:
 * <ul>
 * <li>full opaque cubes and leaves are voxels ({@link SectionMesher});</li>
 * <li>everything else with a body (slabs, stairs, fences, doors, furniture, machines) contributes the quads of its
 * model, cut-out textures only where they are opaque; blocks drawn by a block entity renderer contribute the boxes
 * of their outline shape;</li>
 * <li>modded coloured glass and modded light sources get their colour from their textures.</li>
 * </ul>
 * Client thread only.
 */
final class BlockGeometry {
	static final int NONE = 0, CUBE = 1, PART = 2;
	/** Mesh face word flag: a face of a block model, not of a full cube (so it has no PBR lookup). */
	static final int PART_FACE = 1 << 15;
	/** Texels per block along a cut-out texture: finer textures are sampled at this step. */
	private static final int CUTOUT_RES = 16;
	private static final int MAX_CUTOUT_RECTS = 64;

	private static final Direction[] CULL_DIRS = {Direction.WEST, Direction.EAST, Direction.DOWN, Direction.UP,
		Direction.NORTH, Direction.SOUTH, null};

	private final IdentityHashMap<BlockState, Integer> kinds = new IdentityHashMap<>();
	private final IdentityHashMap<BlockState, Boolean> roofs = new IdentityHashMap<>();
	private final IdentityHashMap<BakedQuad, float[]> quads = new IdentityHashMap<>();
	private final RandomSource random = RandomSource.create();
	private final List<BlockStateModelPart> parts = new ArrayList<>();
	private BlockStateModelSet models;

	/** Picks up the current block models; true when they are new (first use or a resource reload): meshes are out of date. */
	boolean refresh() {
		BlockStateModelSet now = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
		if (now == this.models) return false;
		this.models = now;
		this.kinds.clear();
		this.roofs.clear();
		this.looks.clear();
		this.quads.clear();
		return true;
	}

	private static boolean vanilla(BlockState state) {
		return id(state.getBlock()).getNamespace().equals("minecraft");
	}

	private static Identifier id(Block b) {
		return BuiltInRegistries.BLOCK.getKey(b);
	}

	int kind(BlockState state) {
		if (state.isAir()) return NONE;
		return this.kinds.computeIfAbsent(state, BlockGeometry::classify);
	}

	private static int classify(BlockState state) {
		if (state.getBlock() instanceof LeavesBlock || state.isSolidRender()) return CUBE;
		if (state.is(Blocks.MOVING_PISTON)) return NONE;
		// torches, plants, rails and the like stay out: too thin to matter, and a torch must not shade itself
		boolean body;
		try {
			body = state.canOcclude() || !state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
		} catch (RuntimeException e) {
			body = false; // a modded shape that needs a real world around it
		}
		if (!body) return NONE;
		return state.getRenderShape() == RenderShape.MODEL || state.hasBlockEntity() ? PART : NONE;
	}

	/** Blocks that close off the sky above a column (leaves do not count, so tree shade stays soft). */
	boolean roof(BlockState state) {
		if (state.isAir() || !state.canOcclude()) return false;
		return this.roofs.computeIfAbsent(state, s -> s.isSolidRender()
			|| Block.isFaceFull(s.getOcclusionShape(), Direction.UP) || Block.isFaceFull(s.getOcclusionShape(), Direction.DOWN));
	}

	// ------------------------------------------------------------------ geometry

	/**
	 * Appends the faces of one {@link #PART} block at section-local (x, y, z). {@code occ} is the padded cube grid:
	 * faces against a full cube are skipped, as in the chunk renderer.
	 */
	void emit(BlockState state, BlockPos pos, int x, int y, int z, boolean[] occ, FloatArrayList v, IntArrayList ix, IntArrayList fc) {
		int voxel = x | y << 4 | z << 8 | PART_FACE;
		boolean hasQuads = false;
		if (state.getRenderShape() == RenderShape.MODEL) {
			Vec3 offset = state.getOffset(pos);
			float ox = x + (float) offset.x, oy = y + (float) offset.y, oz = z + (float) offset.z;
			boolean glassy = id(state.getBlock()).getPath().contains("glass");
			for (BlockStateModelPart part : parts(state, pos)) {
				for (Direction d : CULL_DIRS) {
					List<BakedQuad> list = part.getQuads(d);
					if (list.isEmpty()) continue;
					hasQuads = true;
					if (d != null && occ[SectionMesher.idx(x + 1 + d.getStepX(), y + 1 + d.getStepY(), z + 1 + d.getStepZ())]) continue;
					for (BakedQuad q : list) {
						ChunkSectionLayer layer = q.materialInfo().layer();
						// see-through surfaces let the light in; the frame of a clear pane is not worth a shadow
						if (layer == ChunkSectionLayer.TRANSLUCENT || (glassy && layer == ChunkSectionLayer.CUTOUT)) continue;
						float[] r = this.quads.computeIfAbsent(q, BlockGeometry::faces);
						for (int i = 0; i < r.length; i += 12) face(v, ix, fc, r, i, ox, oy, oz, voxel);
					}
				}
			}
		}
		if (hasQuads || !state.hasBlockEntity()) return;
		// drawn by a block entity renderer (chests, modded machines): its outline is the best shape there is. A modded
		// renderer may draw a little inside of it, and a surface inside the box would sit in its shadow: shrink it
		float in = vanilla(state) ? 0f : 1f / 16f;
		List<AABB> boxes;
		try {
			boxes = state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).toAabbs();
		} catch (RuntimeException e) {
			return;
		}
		for (AABB b : boxes) {
			float x0 = (float) b.minX + in, y0 = (float) b.minY, z0 = (float) b.minZ + in;
			float x1 = (float) b.maxX - in, y1 = (float) b.maxY - in, z1 = (float) b.maxZ - in;
			if (x0 < x1 && y0 < y1 && z0 < z1) SectionMesher.box(v, ix, fc, x, y, z, x0, y0, z0, x1, y1, z1, PART_FACE);
		}
	}

	private List<BlockStateModelPart> parts(BlockState state, BlockPos pos) {
		this.parts.clear();
		this.random.setSeed(state.getSeed(pos)); // the chunk renderer's seed: random variants and rotations match
		try {
			this.models.get(state).collectParts(this.random, this.parts);
		} catch (RuntimeException e) {
			this.parts.clear(); // a modded model that cannot be read this way
		}
		return this.parts;
	}

	private static void face(FloatArrayList v, IntArrayList ix, IntArrayList fc, float[] r, int i, float ox, float oy, float oz, int voxel) {
		int base = v.size() / 3;
		for (int k = 0; k < 4; k++) {
			v.add(r[i + k * 3] + ox);
			v.add(r[i + k * 3 + 1] + oy);
			v.add(r[i + k * 3 + 2] + oz);
		}
		ix.add(base); ix.add(base + 1); ix.add(base + 2);
		ix.add(base); ix.add(base + 2); ix.add(base + 3);
		fc.add(voxel | axis(r, i) << 12);
	}

	/** Face direction (low bit unused by the shader, which turns the normal towards the ray), 7 for slanted faces. */
	private static int axis(float[] r, int i) {
		for (int a = 0; a < 3; a++) {
			float p = r[i + a];
			if (Math.abs(r[i + 3 + a] - p) < 1e-4f && Math.abs(r[i + 6 + a] - p) < 1e-4f && Math.abs(r[i + 9 + a] - p) < 1e-4f) return a * 2;
		}
		return 7;
	}

	/** The opaque parts of a quad, 12 floats (4 corners) each, block-local. */
	private static float[] faces(BakedQuad q) {
		float[] whole = new float[12];
		for (int k = 0; k < 4; k++) {
			Vector3fc p = q.position(k);
			whole[k * 3] = p.x();
			whole[k * 3 + 1] = p.y();
			whole[k * 3 + 2] = p.z();
		}
		return q.materialInfo().layer() == ChunkSectionLayer.CUTOUT ? cutout(q, whole) : whole;
	}

	private static float[] cutout(BakedQuad q, float[] whole) {
		TextureAtlasSprite sprite = q.materialInfo().sprite();
		NativeImage im = ((SpriteContentsAccessor) sprite.contents()).rtcraft$image();
		float su = sprite.getU1() - sprite.getU0(), sv = sprite.getV1() - sprite.getV0();
		if (im == null || im.isClosed() || su == 0f || sv == 0f) return whole;
		float[] u = new float[4], w = new float[4];
		float u0 = 9f, u1 = -9f, v0 = 9f, v1 = -9f;
		for (int k = 0; k < 4; k++) {
			u[k] = Math.clamp((UVPair.unpackU(q.packedUV(k)) - sprite.getU0()) / su, 0f, 1f);
			w[k] = Math.clamp((UVPair.unpackV(q.packedUV(k)) - sprite.getV0()) / sv, 0f, 1f);
			u0 = Math.min(u0, u[k]); u1 = Math.max(u1, u[k]);
			v0 = Math.min(v0, w[k]); v1 = Math.max(v1, w[k]);
		}
		// position as a function of the texture coordinate: corner 0 plus two edges
		float du1 = u[1] - u[0], dv1 = w[1] - w[0], du3 = u[3] - u[0], dv3 = w[3] - w[0];
		float det = du1 * dv3 - du3 * dv1;
		if (Math.abs(det) < 1e-7f) return whole;
		int tw = sprite.contents().width(), th = sprite.contents().height();
		int nx = Math.min(tw, CUTOUT_RES), ny = Math.min(th, CUTOUT_RES);
		int cx0 = (int) Math.floor(u0 * nx + 1e-3f), cx1 = Math.min(nx, (int) Math.ceil(u1 * nx - 1e-3f));
		int cy0 = (int) Math.floor(v0 * ny + 1e-3f), cy1 = Math.min(ny, (int) Math.ceil(v1 * ny - 1e-3f));
		int cw = cx1 - cx0, ch = cy1 - cy0;
		if (cw <= 0 || ch <= 0) return whole;
		boolean[] solid = new boolean[cw * ch];
		int filled = 0;
		for (int cy = 0; cy < ch; cy++) {
			for (int cx = 0; cx < cw; cx++) {
				int px = Math.min(tw - 1, (int) ((cx0 + cx + 0.5f) * tw / nx)), py = Math.min(th - 1, (int) ((cy0 + cy + 0.5f) * th / ny));
				if ((im.getPixel(px, py) >>> 24) >= 128) {
					solid[cy * cw + cx] = true;
					filled++;
				}
			}
		}
		if (filled == cw * ch) return whole;
		// greedy rectangles of opaque texels
		FloatArrayList out = new FloatArrayList();
		int rects = 0;
		for (int cy = 0; cy < ch; cy++) {
			for (int cx = 0; cx < cw; cx++) {
				if (!solid[cy * cw + cx]) continue;
				int ex = cx + 1;
				while (ex < cw && solid[cy * cw + ex]) ex++;
				int ey = cy + 1;
				grow:
				while (ey < ch) {
					for (int i = cx; i < ex; i++) if (!solid[ey * cw + i]) break grow;
					ey++;
				}
				for (int yy = cy; yy < ey; yy++) java.util.Arrays.fill(solid, yy * cw + cx, yy * cw + ex, false);
				if (++rects > MAX_CUTOUT_RECTS) return filled * 2 > cw * ch ? whole : new float[0];
				float ru0 = Math.max(u0, (float) (cx0 + cx) / nx), ru1 = Math.min(u1, (float) (cx0 + ex) / nx);
				float rv0 = Math.max(v0, (float) (cy0 + cy) / ny), rv1 = Math.min(v1, (float) (cy0 + ey) / ny);
				float[] cu = {ru0, ru1, ru1, ru0}, cv = {rv0, rv0, rv1, rv1};
				for (int k = 0; k < 4; k++) {
					float a = cu[k] - u[0], b = cv[k] - w[0];
					float s = (a * dv3 - b * du3) / det, t = (b * du1 - a * dv1) / det;
					for (int c = 0; c < 3; c++) out.add(whole[c] + s * (whole[3 + c] - whole[c]) + t * (whole[9 + c] - whole[c]));
				}
			}
		}
		return out.toFloatArray();
	}

	// ------------------------------------------------------------------ the look of a face (for reflections)

	/** Per face direction (-X, +X, -Y, +Y, -Z, +Z): where its texture lies in the block atlas, and its tint index. */
	private record Look(int[] sprite, int[] tint) {}

	private static final Direction[] FACES = {Direction.WEST, Direction.EAST, Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH};
	private final IdentityHashMap<BlockState, Look> looks = new IdentityHashMap<>();

	/** Atlas texel x | y << 14 | log2(size) << 28 of the texture on face f (0..5, anything else: slanted); 0 when unknown. */
	int faceSprite(BlockState state, int f) {
		return look(state).sprite[f < 6 ? f : 3];
	}

	/** Biome (or other) colour of that face as 0xRRGGBB. */
	int faceTint(BlockState state, int f, net.minecraft.client.multiplayer.ClientLevel level, BlockPos pos) {
		int index = look(state).tint[f < 6 ? f : 3];
		if (index < 0) return 0xFFFFFF;
		try {
			var source = Minecraft.getInstance().getBlockColors().getTintSource(state, index);
			return source == null ? 0xFFFFFF : source.colorInWorld(state, level, pos) & 0xFFFFFF;
		} catch (RuntimeException e) {
			return 0xFFFFFF; // a modded colour that needs more than this
		}
	}

	private Look look(BlockState state) {
		Look l = this.looks.get(state);
		if (l == null) this.looks.put(state, l = findLook(state));
		return l;
	}

	private Look findLook(BlockState state) {
		int[] sprite = new int[6], tint = new int[6];
		java.util.Arrays.fill(tint, -1);
		if (this.models == null) return new Look(sprite, tint);
		List<BlockStateModelPart> model = parts(state, BlockPos.ZERO);
		for (int f = 0; f < 6; f++) {
			BakedQuad found = null;
			for (BlockStateModelPart part : model) {
				if (found == null && !part.getQuads(FACES[f]).isEmpty()) found = part.getQuads(FACES[f]).get(0);
			}
			for (BlockStateModelPart part : model) {
				for (BakedQuad q : part.getQuads(null)) if (found == null && q.direction() == FACES[f]) found = q;
			}
			if (found != null) {
				sprite[f] = place(found.materialInfo().sprite());
				tint[f] = found.materialInfo().tintIndex();
				continue;
			}
			try { // drawn by a renderer of its own (chests): the colour of its particles
				sprite[f] = place(this.models.get(state).particleMaterial().sprite());
			} catch (RuntimeException e) {
				sprite[f] = 0;
			}
		}
		return new Look(sprite, tint);
	}

	private static int place(TextureAtlasSprite s) {
		float du = s.getU1() - s.getU0(), dv = s.getV1() - s.getV0();
		int w = s.contents().width(), h = s.contents().height();
		if (du <= 0f || dv <= 0f || w <= 0) return 0;
		// the atlas size follows from how much of it the sprite covers
		int x = Math.round(s.getU0() * w / du), y = Math.round(s.getV0() * h / dv);
		int log = 31 - Integer.numberOfLeadingZeros(Math.min(w, h));
		return x >= 1 << 14 || y >= 1 << 14 ? 0 : x | y << 14 | Math.min(log, 15) << 28;
	}

	// ------------------------------------------------------------------ colours from textures (modded blocks)

	/** Filter colour of a modded see-through block as 0xRRGGBB, or -1 when it does not tint the light. */
	int glassTexture(BlockState state) {
		boolean shape;
		try {
			shape = state.getBlock() instanceof CrossCollisionBlock
				|| Block.isShapeFullBlock(state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
		} catch (RuntimeException e) {
			return -1;
		}
		if (!shape || state.canOcclude() || !state.getFluidState().isEmpty() || state.getRenderShape() != RenderShape.MODEL) return -1;
		double r = 0, g = 0, b = 0, alpha = 0, n = 0;
		for (TextureAtlasSprite s : sprites(state, true)) {
			NativeImage im = ((SpriteContentsAccessor) s.contents()).rtcraft$image();
			if (im == null || im.isClosed()) continue;
			for (int y = 0; y < s.contents().height(); y++) {
				for (int x = 0; x < s.contents().width(); x++) {
					int p = im.getPixel(x, y);
					double a = (p >>> 24) / 255.0;
					r += (p >> 16 & 255) * a;
					g += (p >> 8 & 255) * a;
					b += (p & 255) * a;
					alpha += a;
					n++;
				}
			}
		}
		if (n == 0) return -1;
		if (alpha / n < 0.12) return 0xFFFFFF; // nearly clear: filters nothing, but reflects
		double k = Math.min(1.0, alpha / n * 2.0); // thinly tinted glass filters less
		int cr = (int) Math.round(255 + (r / alpha - 255) * k), cg = (int) Math.round(255 + (g / alpha - 255) * k), cb = (int) Math.round(255 + (b / alpha - 255) * k);
		return cr << 16 | cg << 8 | cb;
	}

	/** Colour of the light a modded lamp gives off: that of the bright, colourful pixels of its texture; null if unknown. */
	float[] lightTexture(BlockState state) {
		double r = 0, g = 0, b = 0, sum = 0;
		for (TextureAtlasSprite s : sprites(state, false)) {
			NativeImage im = ((SpriteContentsAccessor) s.contents()).rtcraft$image();
			if (im == null || im.isClosed()) continue;
			for (int y = 0; y < s.contents().height(); y++) {
				for (int x = 0; x < s.contents().width(); x++) {
					int p = im.getPixel(x, y);
					if ((p >>> 24) < 128) continue;
					double pr = (p >> 16 & 255) / 255.0, pg = (p >> 8 & 255) / 255.0, pb = (p & 255) / 255.0;
					double hi = Math.max(pr, Math.max(pg, pb)), lo = Math.min(pr, Math.min(pg, pb));
					double w = Math.pow(hi, 6) * (0.1 + (hi - lo));
					r += pr * w;
					g += pg * w;
					b += pb * w;
					sum += w;
				}
			}
		}
		if (sum < 1e-6) return null;
		double hi = Math.max(r, Math.max(g, b));
		return new float[] {(float) Math.max(r / hi, 0.1), (float) Math.max(g / hi, 0.1), (float) Math.max(b / hi, 0.1)};
	}

	private java.util.Set<TextureAtlasSprite> sprites(BlockState state, boolean translucentOnly) {
		java.util.Set<TextureAtlasSprite> out = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
		if (this.models == null) return out;
		for (BlockStateModelPart part : parts(state, BlockPos.ZERO)) {
			for (Direction d : CULL_DIRS) {
				for (BakedQuad q : part.getQuads(d)) {
					if (!translucentOnly || q.materialInfo().layer() == ChunkSectionLayer.TRANSLUCENT) out.add(q.materialInfo().sprite());
				}
			}
		}
		if (out.isEmpty() && !translucentOnly) {
			BlockStateModel m = this.models.get(state);
			if (m != this.models.missingModel()) out.add(m.particleMaterial().sprite());
		}
		return out;
	}
}
