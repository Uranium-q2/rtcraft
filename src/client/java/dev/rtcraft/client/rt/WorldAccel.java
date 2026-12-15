package dev.rtcraft.client.rt;

import static dev.rtcraft.client.rt.VkMem.check;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceProperties2;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import dev.rtcraft.client.RTCraftClient;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

/**
 * World acceleration structure: one BLAS per 16^3 section (built from block occupancy, independent of
 * the renderer, so it works with vanilla and Sodium), one TLAS rebuilt every client tick around the player.
 * Everything runs on the client (render) thread; at most one batch is in flight, guarded by a fence.
 */
public final class WorldAccel implements AutoCloseable {
	private static final int RADIUS_CHUNKS = Integer.getInteger("rtcraft.radius", 8);
	private static final long MESH_BUDGET_NS = 3_000_000L;
	private static final int MAX_BUILDS_PER_TICK = 64;
	private static final int PROBE_EVERY_TICKS = 100;

	/** mats: per-face PBR material words (see {@link #faceMaterials}), or null. */
	private record SectionAS(long blas, GpuAlloc.Buf storage, long address, int triangles, GpuAlloc.Buf mats) {}

	private record PendingBuild(long key, boolean glass, long blas, GpuAlloc.Buf storage, int triangles, GpuAlloc.Buf mats,
		VkAccelerationStructureBuildGeometryInfoKHR.Buffer info, long scratchSize, int primitiveCount) {}

	private final VkDevice dev;
	private final VulkanQueue queue;
	private final GpuAlloc alloc;
	private final long scratchAlign;
	private final RtProbe probe;

	private final Long2ObjectOpenHashMap<SectionAS> sections = new Long2ObjectOpenHashMap<>();
	/** Glass (clear, stained, tinted), one non-opaque BLAS per section (TLAS mask 0x02); mats hold the glass colours. */
	private final Long2ObjectOpenHashMap<SectionAS> glassSections = new Long2ObjectOpenHashMap<>();
	/** Marks ice in the glass words of a snapshot (above SectionMesher's pane bits). */
	private static final int ICE = 1 << 30;
	private final int[] snapGlass = new int[4096];
	private boolean snapHasGlass;
	/** Voxels (x | y << 4 | z << 8) of blocks that are neither full cubes nor empty: slabs, stairs, modded furniture... */
	private final it.unimi.dsi.fastutil.ints.IntArrayList snapParts = new it.unimi.dsi.fastutil.ints.IntArrayList();
	private static final BlockGeometry GEOMETRY = new BlockGeometry();
	private GpuAlloc.Buf matTable;
	private int pbrGeneration = PbrMaterials.generation();
	private final BlockState[] snapStates = new BlockState[4096];
	private final LongOpenHashSet dirty = new LongOpenHashSet();
	private final LongOpenHashSet pendingRemove = new LongOpenHashSet();
	private ClientLevel level;

	private final long cmdPool;
	private final VkCommandBuffer cmd;
	private final long fence;
	private boolean inFlight;
	private final List<GpuAlloc.Buf> transientBufs = new ArrayList<>();

	private long tlas;
	private GpuAlloc.Buf tlasBuf;
	private GpuAlloc.Buf instBuf;
	private int originX, originY, originZ;
	private int instanceCount;

	private long ticks;
	private boolean probeInFlight;
	private double probeExpected;
	private long totalTriangles;

	public WorldAccel(VulkanDevice vulkanDevice) {
		this.dev = vulkanDevice.vkDevice();
		this.queue = vulkanDevice.graphicsQueue();
		this.alloc = new GpuAlloc(this.dev);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkPhysicalDeviceAccelerationStructurePropertiesKHR asProps = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack).sType$Default();
			vkGetPhysicalDeviceProperties2(this.dev.getPhysicalDevice(), VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(asProps.address()));
			this.scratchAlign = Math.max(1, asProps.minAccelerationStructureScratchOffsetAlignment());

			LongBuffer lb = stack.mallocLong(1);
			check(vkCreateCommandPool(this.dev, VkCommandPoolCreateInfo.calloc(stack).sType$Default()
				.flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
				.queueFamilyIndex(this.queue.queueFamilyIndex()), null, lb), "vkCreateCommandPool");
			this.cmdPool = lb.get(0);
			PointerBuffer pcb = stack.mallocPointer(1);
			check(vkAllocateCommandBuffers(this.dev, VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
				.commandPool(this.cmdPool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), pcb), "vkAllocateCommandBuffers");
			this.cmd = new VkCommandBuffer(pcb.get(0), this.dev);
			check(vkCreateFence(this.dev, VkFenceCreateInfo.calloc(stack).sType$Default(), null, lb), "vkCreateFence");
			this.fence = lb.get(0);
		}
		this.probe = new RtProbe(this.dev, this.alloc);
		RTCraftClient.LOG.info("World acceleration structure ready (radius {} chunks)", RADIUS_CHUNKS);
	}

	// ------------------------------------------------------------------ events (client thread)

	/** Chunk events can arrive before the first tick in a new world, so switch levels from either side. */
	private void switchLevel(ClientLevel lvl) {
		if (lvl == this.level) return;
		resetWorld();
		this.level = lvl;
		this.needsScan = true;
	}

	/** Marks every already-loaded chunk around the player (covers chunks loaded before we noticed the world). */
	private void scanLoadedChunks(int psx, int psz) {
		for (int cx = psx - RADIUS_CHUNKS; cx <= psx + RADIUS_CHUNKS; cx++) {
			for (int cz = psz - RADIUS_CHUNKS; cz <= psz + RADIUS_CHUNKS; cz++) {
				LevelChunk c = getChunk(cx, cz);
				if (c != null) markColumn(c, cx, cz);
			}
		}
	}

	private boolean needsScan;

	public void onChunkLoad(ClientLevel lvl, LevelChunk chunk) {
		switchLevel(lvl);
		int cx = chunk.getPos().x(), cz = chunk.getPos().z();
		markColumn(chunk, cx, cz);
		// neighbours' border faces may now be culled differently
		for (int[] d : new int[][] {{-1, 0}, {1, 0}, {0, -1}, {0, 1}}) {
			LevelChunk n = getChunk(cx + d[0], cz + d[1]);
			if (n != null) markColumn(n, cx + d[0], cz + d[1]);
		}
	}

	public void onChunkUnload(ClientLevel lvl, LevelChunk chunk) {
		if (lvl != this.level) return;
		int cx = chunk.getPos().x(), cz = chunk.getPos().z();
		this.columnTops.remove(colKey(cx, cz));
		int minSy = lvl.getMinSectionY();
		for (int i = 0; i < lvl.getSectionsCount(); i++) {
			long key = SectionPos.asLong(cx, minSy + i, cz);
			this.dirty.remove(key);
			if (this.sections.containsKey(key) || this.glassSections.containsKey(key)) this.pendingRemove.add(key);
			removeLights(key);
		}
	}

	public void onBlockChanged(BlockPos pos) {
		int sx = pos.getX() >> 4, sy = pos.getY() >> 4, sz = pos.getZ() >> 4;
		this.dirty.add(SectionPos.asLong(sx, sy, sz));
		int lx = pos.getX() & 15, ly = pos.getY() & 15, lz = pos.getZ() & 15;
		if (lx == 0) this.dirty.add(SectionPos.asLong(sx - 1, sy, sz));
		if (lx == 15) this.dirty.add(SectionPos.asLong(sx + 1, sy, sz));
		if (ly == 0) this.dirty.add(SectionPos.asLong(sx, sy - 1, sz));
		if (ly == 15) this.dirty.add(SectionPos.asLong(sx, sy + 1, sz));
		if (lz == 0) this.dirty.add(SectionPos.asLong(sx, sy, sz - 1));
		if (lz == 15) this.dirty.add(SectionPos.asLong(sx, sy, sz + 1));
	}

	private void markColumn(LevelChunk chunk, int cx, int cz) {
		LevelChunkSection[] secs = chunk.getSections();
		for (int i = 0; i < secs.length; i++) {
			if (secs[i] != null && !secs[i].hasOnlyAir()) {
				this.dirty.add(SectionPos.asLong(cx, chunk.getSectionYFromSectionIndex(i), cz));
			}
		}
	}

	// ------------------------------------------------------------------ per tick

	public void tick(Minecraft mc) {
		switchLevel(mc.level);
		if (this.level == null || mc.player == null) return;

		if (this.inFlight) {
			if (vkGetFenceStatus(this.dev, this.fence) != VK_SUCCESS) return; // GPU still busy: try next tick
			finishBatch();
		}
		if (OtherShaders.active()) return; // nothing is traced: changes pile up until our graphics are back
		this.ticks++;
		if (this.pbrGeneration != PbrMaterials.generation()) {
			// resource packs changed: every section needs its face materials again
			this.pbrGeneration = PbrMaterials.generation();
			this.dirty.addAll(this.sections.keySet());
		}

		if (GEOMETRY.refresh()) {
			// block models or textures changed: shapes, holes and colours may all differ
			this.glassCache.clear();
			COLOUR_CACHE.clear();
			this.columnTops.clear();
			this.needsScan = true;
		}

		Vec3 eye = mc.player.getEyePosition();
		int psx = Mth.floorDiv(eye.x), psy = Mth.floorDiv(eye.y), psz = Mth.floorDiv(eye.z);

		if (this.needsScan) {
			this.needsScan = false;
			scanLoadedChunks(psx, psz);
		}
		for (long key : this.pendingRemove) {
			destroySection(this.sections.remove(key));
			destroySection(this.glassSections.remove(key));
		}
		this.pendingRemove.clear();
		if (this.ticks % 40 == 0) evictFar(psx, psz);

		try (MemoryStack stack = MemoryStack.stackPush()) {
			check(vkResetCommandBuffer(this.cmd, 0), "vkResetCommandBuffer");
			check(vkBeginCommandBuffer(this.cmd, VkCommandBufferBeginInfo.calloc(stack).sType$Default()
				.flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer");
			// earlier game frames on this queue may still trace against the TLAS we are about to rebuild
			VkMemoryBarrier.Buffer before = VkMemoryBarrier.calloc(1, stack).sType$Default()
				.srcAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
				.dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
			vkCmdPipelineBarrier(this.cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, before, null, null);

			boolean built = buildDirtySections(stack, psx, psy, psz);
			boolean tlasBuilt = buildTlas(stack, psx, psy, psz, built);
			if (tlasBuilt) updateHeights();
			if (tlasBuilt || this.lightsDirty) updateLights();

			if (tlasBuilt && this.ticks % PROBE_EVERY_TICKS == 0) {
				this.probeExpected = cpuDistanceDown(eye);
				this.probe.record(this.cmd, this.tlas,
					(float) (eye.x - this.originX), (float) (eye.y - this.originY), (float) (eye.z - this.originZ),
					0f, -1f, 0f, 400f);
				this.probeInFlight = true;
			}

			check(vkEndCommandBuffer(this.cmd), "vkEndCommandBuffer");
			if (!built && !tlasBuilt) return; // empty command buffer: nothing to submit

			check(vkResetFences(this.dev, this.fence), "vkResetFences");
			check(vkQueueSubmit(this.queue.vkQueue(), VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(this.cmd)), this.fence), "vkQueueSubmit");
			this.inFlight = true;
		}
	}

	private void finishBatch() {
		this.inFlight = false;
		for (GpuAlloc.Buf b : this.transientBufs) b.free();
		this.transientBufs.clear();
		if (this.probeInFlight) {
			this.probeInFlight = false;
			float gpu = this.probe.resultT();
			RTCraftClient.LOG.info(
				"RT world: {} sections, {} triangles, {} MB GPU, {} dirty, {} water columns, {} lights | probe down: GPU t={} CPU t={} -> {}",
				this.sections.size(), this.totalTriangles, this.alloc.liveBytes() / (1024 * 1024), this.dirty.size(), this.waterColumns, this.lightTotal,
				String.format("%.3f", gpu), String.format("%.3f", this.probeExpected),
				Double.isNaN(this.probeExpected) ? "SKIPPED (block model below)" : (this.probeExpected < 0 && gpu < 0) || Math.abs(gpu - this.probeExpected) < 0.01 ? "MATCH" : "MISMATCH");
		}
	}

	// ------------------------------------------------------------------ BLAS

	private boolean buildDirtySections(MemoryStack stack, int psx, int psy, int psz) {
		if (this.dirty.isEmpty()) return false;

		// nearest dirty sections inside the radius first
		LongArrayList candidates = new LongArrayList();
		for (long key : this.dirty) {
			if (Math.abs(SectionPos.x(key) - psx) <= RADIUS_CHUNKS && Math.abs(SectionPos.z(key) - psz) <= RADIUS_CHUNKS) {
				candidates.add(key);
			}
		}
		candidates.sort((a, b) -> Integer.compare(dist2(a, psx, psy, psz), dist2(b, psx, psy, psz)));

		List<PendingBuild> builds = new ArrayList<>();
		long deadline = System.nanoTime() + MESH_BUDGET_NS;
		long scratchTotal = 0;
		for (int i = 0; i < candidates.size() && builds.size() < MAX_BUILDS_PER_TICK && System.nanoTime() < deadline; i++) {
			long key = candidates.getLong(i);
			this.dirty.remove(key);
			invalidateColumn(key);
			boolean[] occ = snapshot(key);
			if (occ == null) removeLights(key);
			SectionMesher.Mesh mesh = occ == null ? null : SectionMesher.mesh(occ, (v, ix, fc) -> emitParts(key, occ, v, ix, fc));
			SectionMesher.Mesh glass = occ == null || !this.snapHasGlass ? null : SectionMesher.meshGlass(this.snapGlass, occ);
			if (glass == null || glass.triangleCount() == 0) {
				destroySection(this.glassSections.remove(key));
			} else {
				int[] colours = new int[glass.faces().length];
				for (int f = 0; f < colours.length; f++) {
					int fp = glass.faces()[f]; // x | y << 4 | z << 8
					// colour and, for the reflections, the face direction + 1 in bits 25..27
					int word = this.snapGlass[((fp >> 4 & 15) * 16 + (fp >> 8 & 15)) * 16 + (fp & 15)];
					colours[f] = word & 0x1FFFFFF | ((fp >> 12 & 7) + 1) << 25 | ((word & ICE) != 0 ? 1 << 28 : 0);
				}
				PendingBuild gb = prepareBlas(stack, key, glass, colours, true);
				scratchTotal += alignUp(gb.scratchSize, this.scratchAlign);
				builds.add(gb);
			}
			if (mesh == null || mesh.triangleCount() == 0) {
				destroySection(this.sections.remove(key));
				continue;
			}
			PendingBuild pb = prepareBlas(stack, key, mesh, faceMaterials(key, mesh), false);
			scratchTotal += alignUp(pb.scratchSize, this.scratchAlign);
			builds.add(pb);
		}
		if (builds.isEmpty()) return false;

		GpuAlloc.Buf scratch = this.alloc.create(scratchTotal + this.scratchAlign, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.DEVICE, this.scratchAlign);
		this.transientBufs.add(scratch);
		long scratchAddr = alignUp(scratch.address, this.scratchAlign);
		for (PendingBuild pb : builds) {
			pb.info.scratchData().deviceAddress(scratchAddr);
			scratchAddr += alignUp(pb.scratchSize, this.scratchAlign);
			VkAccelerationStructureBuildRangeInfoKHR.Buffer range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack).primitiveCount(pb.primitiveCount);
			vkCmdBuildAccelerationStructuresKHR(this.cmd, pb.info, stack.pointers(range.address()));

			long address = vkGetAccelerationStructureDeviceAddressKHR(this.dev,
				VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack).sType$Default().accelerationStructure(pb.blas));
			SectionAS old = (pb.glass ? this.glassSections : this.sections).put(pb.key, new SectionAS(pb.blas, pb.storage, address, pb.triangles, pb.mats));
			destroySection(old);
			this.totalTriangles += pb.triangles;
		}

		VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
			.srcAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR)
			.dstAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR);
		vkCmdPipelineBarrier(this.cmd, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
			VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, 0, barrier, null, null);
		return true;
	}

	private void emitParts(long key, boolean[] occ, it.unimi.dsi.fastutil.floats.FloatArrayList v,
			it.unimi.dsi.fastutil.ints.IntArrayList ix, it.unimi.dsi.fastutil.ints.IntArrayList fc) {
		int bx = SectionPos.x(key) << 4, by = SectionPos.y(key) << 4, bz = SectionPos.z(key) << 4;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int i = 0; i < this.snapParts.size(); i++) {
			int voxel = this.snapParts.getInt(i);
			int x = voxel & 15, y = voxel >> 4 & 15, z = voxel >> 8 & 15;
			GEOMETRY.emit(this.snapStates[(y * 16 + z) * 16 + x], pos.set(bx + x, by + y, bz + z), x, y, z, occ, v, ix, fc);
		}
	}

	private PendingBuild prepareBlas(MemoryStack stack, long key, SectionMesher.Mesh mesh, int[] mats, boolean glass) {
		GpuAlloc.Buf mb = null;
		if (mats != null) {
			mb = this.alloc.create(mats.length * 4L, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.UPLOAD, 16);
			MemoryUtil.memIntBuffer(mb.mapped, mats.length).put(mats);
			mb.flush();
		}
		GpuAlloc.Buf vb = this.alloc.create(mesh.vertices().length * 4L,
			VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, GpuAlloc.Kind.UPLOAD, 16);
		MemoryUtil.memFloatBuffer(vb.mapped, mesh.vertices().length).put(mesh.vertices());
		vb.flush();
		GpuAlloc.Buf ib = this.alloc.create(mesh.indices().length * 4L,
			VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, GpuAlloc.Kind.UPLOAD, 16);
		MemoryUtil.memIntBuffer(ib.mapped, mesh.indices().length).put(mesh.indices());
		ib.flush();
		this.transientBufs.add(vb);
		this.transientBufs.add(ib);

		VkAccelerationStructureGeometryKHR.Buffer geom = VkAccelerationStructureGeometryKHR.calloc(1, stack);
		// glass is not opaque, so a ray query sees every glass face it crosses (each tints the light once)
		geom.sType$Default().geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR)
			.flags(glass ? VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR : VK_GEOMETRY_OPAQUE_BIT_KHR);
		VkAccelerationStructureGeometryTrianglesDataKHR tri = geom.geometry().triangles();
		tri.sType$Default()
			.vertexFormat(VK_FORMAT_R32G32B32_SFLOAT)
			.vertexStride(12)
			.maxVertex(mesh.vertexCount() - 1)
			.indexType(VK_INDEX_TYPE_UINT32);
		tri.vertexData().deviceAddress(vb.address);
		tri.indexData().deviceAddress(ib.address);

		VkAccelerationStructureBuildGeometryInfoKHR.Buffer info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
		info.sType$Default()
			.type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
			.flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
			.mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
			.geometryCount(1)
			.pGeometries(geom);

		int prims = mesh.triangleCount();
		VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
		vkGetAccelerationStructureBuildSizesKHR(this.dev, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info.get(0), stack.ints(prims), sizes);

		GpuAlloc.Buf storage = this.alloc.create(sizes.accelerationStructureSize(),
			VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, GpuAlloc.Kind.DEVICE, 256);
		long blas = createAs(stack, storage, VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
		info.dstAccelerationStructure(blas);
		return new PendingBuild(key, glass, blas, storage, prims, mb, info, sizes.buildScratchSize(), prims);
	}

	// ------------------------------------------------------------------ TLAS

	private boolean buildTlas(MemoryStack stack, int psx, int psy, int psz, boolean blasChanged) {
		int n = this.sections.size() + this.glassSections.size();
		if (n == 0) return false;
		int ox = psx << 4, oy = psy << 4, oz = psz << 4;
		boolean originMoved = ox != this.originX || oy != this.originY || oz != this.originZ;
		boolean probeTick = this.ticks % PROBE_EVERY_TICKS == 0;
		if (!blasChanged && !originMoved && this.tlas != 0 && n == this.instanceCount && !probeTick) return false;
		this.originX = ox;
		this.originY = oy;
		this.originZ = oz;

		long instBytes = (long) n * VkAccelerationStructureInstanceKHR.SIZEOF;
		if (this.instBuf == null || this.instBuf.size < instBytes) {
			if (this.instBuf != null) this.instBuf.free();
			this.instBuf = this.alloc.create(instBytes + instBytes / 2 + VkAccelerationStructureInstanceKHR.SIZEOF,
				VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, GpuAlloc.Kind.UPLOAD, 16);
		}
		long p = this.instBuf.mapped;
		// instance i -> device address of its section's face materials (0 = none), read by the resolve shader
		GpuAlloc.Buf table = this.alloc.create(Math.max(8L, n * 8L), VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.UPLOAD, 16);
		int i = 0;
		for (int pass = 0; pass < 2; pass++) {
		var it = (pass == 0 ? this.sections : this.glassSections).long2ObjectEntrySet().fastIterator();
		while (it.hasNext()) {
			var e = it.next();
			long key = e.getLongKey();
			long instAddr = p + (long) i * VkAccelerationStructureInstanceKHR.SIZEOF;
			VkAccelerationStructureInstanceKHR inst = VkAccelerationStructureInstanceKHR.create(instAddr);
			// 3x4 row-major transform at offset 0: identity rotation + section offset from the TLAS origin
			long m = instAddr + VkAccelerationStructureInstanceKHR.TRANSFORM;
			float[] row = {
				1f, 0f, 0f, (SectionPos.x(key) << 4) - ox,
				0f, 1f, 0f, (SectionPos.y(key) << 4) - oy,
				0f, 0f, 1f, (SectionPos.z(key) << 4) - oz};
			for (int j = 0; j < 12; j++) MemoryUtil.memPutFloat(m + j * 4L, row[j]);
			SectionAS sec = e.getValue();
			MemoryUtil.memPutLong(table.mapped + i * 8L, sec.mats != null ? sec.mats.address : 0L);
			inst.instanceCustomIndex(i)
				.mask(pass == 0 ? 0x01 : 0x02) // 0x01 opaque blocks, 0x02 tinted glass
				.instanceShaderBindingTableRecordOffset(0)
				.flags(VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR)
				.accelerationStructureReference(e.getValue().address);
			i++;
		}
		}
		this.instBuf.flush();
		table.flush();
		GpuAlloc.Buf oldTable = this.matTable;
		if (oldTable != null) RtContext.defer(oldTable::free);
		this.matTable = table;
		this.instanceCount = n;

		VkAccelerationStructureGeometryKHR.Buffer geom = VkAccelerationStructureGeometryKHR.calloc(1, stack);
		geom.sType$Default().geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR).flags(VK_GEOMETRY_OPAQUE_BIT_KHR);
		geom.geometry().instances().sType$Default().arrayOfPointers(false).data().deviceAddress(this.instBuf.address);
		VkAccelerationStructureBuildGeometryInfoKHR.Buffer info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
		info.sType$Default()
			.type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
			.flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR)
			.mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
			.geometryCount(1)
			.pGeometries(geom);
		VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
		vkGetAccelerationStructureBuildSizesKHR(this.dev, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info.get(0), stack.ints(n), sizes);

		if (this.tlasBuf == null || this.tlasBuf.size < sizes.accelerationStructureSize()) {
			long oldTlas = this.tlas;
			GpuAlloc.Buf oldBuf = this.tlasBuf;
			VkDevice d = this.dev;
			RtContext.defer(() -> {
				if (oldTlas != 0) vkDestroyAccelerationStructureKHR(d, oldTlas, null);
				if (oldBuf != null) oldBuf.free();
			});
			this.tlasBuf = this.alloc.create(sizes.accelerationStructureSize() * 3 / 2 + 4096,
				VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, GpuAlloc.Kind.DEVICE, 256);
			this.tlas = createAs(stack, this.tlasBuf, VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR);
		}
		GpuAlloc.Buf scratch = this.alloc.create(sizes.buildScratchSize() + this.scratchAlign,
			VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.DEVICE, this.scratchAlign);
		this.transientBufs.add(scratch);
		info.dstAccelerationStructure(this.tlas);
		info.scratchData().deviceAddress(alignUp(scratch.address, this.scratchAlign));

		VkAccelerationStructureBuildRangeInfoKHR.Buffer range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack).primitiveCount(n);
		vkCmdBuildAccelerationStructuresKHR(this.cmd, info, stack.pointers(range.address()));

		VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
			.srcAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR)
			.dstAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
		vkCmdPipelineBarrier(this.cmd, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
			VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, barrier, null, null);
		return true;
	}

	// ------------------------------------------------------------------ world data (client thread)

	private final java.util.IdentityHashMap<net.minecraft.world.level.block.Block, Integer> glassCache = new java.util.IdentityHashMap<>();

	/** Light-filtering colour of glass blocks and panes (white: clear) as 0xRRGGBB | 1 << 24, or 0 for everything else. */
	private int glassColour(BlockState bs) {
		return this.glassCache.computeIfAbsent(bs.getBlock(), b -> {
			String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b).getPath();
			if (!net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b).getNamespace().equals("minecraft")) {
				int c = GEOMETRY.glassTexture(b.defaultBlockState()); // glass from other mods: the colour of its texture
				return c < 0 ? 0 : 0x1000000 | c;
			}
			if (id.equals("tinted_glass")) return 0x1000000 | 0x2A2630;
			// ice shines like water; only faintly blue
			if (id.equals("ice") || id.equals("frosted_ice") || id.equals("packed_ice") || id.equals("blue_ice")) return 0x1000000 | 0xE6F2F6 | ICE;
			if (id.equals("glass") || id.equals("glass_pane")) return 0x1FFFFFF; // filters nothing, but reflects
			// panes filter the light like the block they sit in (the window is thin, the colour is the same)
			if (!id.endsWith("stained_glass") && !id.endsWith("stained_glass_pane")) return 0;
			// panes have no map colour of their own: take the one of the matching glass block
			net.minecraft.world.level.block.Block src = id.endsWith("_pane")
				? net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(net.minecraft.resources.Identifier
					.fromNamespaceAndPath(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b).getNamespace(), id.substring(0, id.length() - 5)))
				: b;
			return 0x1000000 | (src.defaultMapColor().col & 0xFFFFFF);
		});
	}

	/** Blocks that go into the RT geometry as full cubes: opaque ones plus leaves (so trees cast shadows). */
	private static boolean occludes(BlockState state) {
		return GEOMETRY.kind(state) == BlockGeometry.CUBE;
	}

	/** Blocks that count as "roof" for the sky-exposure heightmap: leaves are ignored, so tree shade stays. */
	private static boolean roof(BlockState state) {
		return GEOMETRY.roof(state);
	}

	// ------------------------------------------------------------------ sky heightmap

	/**
	 * Per chunk column, 768 entries (z*16+x): [0, 256) world Y of the first air block above the highest roof block,
	 * [256, 512) world Y of the top water block when the column ends in water, or of the first water below a block
	 * over it (pier, overhang, leaves, a bridge or house high above; see columnTops), else NO_WATER;
	 * [512, 768) the next water surface below that body of water (the sea under a raised pool), else NO_WATER.
	 */
	private static final int NO_WATER = Integer.MIN_VALUE / 2;
	private final Long2ObjectOpenHashMap<int[]> columnTops = new Long2ObjectOpenHashMap<>();
	private GpuAlloc.Buf heights;
	private int heightsOriginY;
	private int waterColumns;

	private int[] columnTops(int cx, int cz) {
		long key = colKey(cx, cz);
		int[] tops = this.columnTops.get(key);
		if (tops != null) return tops;
		LevelChunk chunk = getChunk(cx, cz);
		if (chunk == null) return null;
		tops = new int[768];
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		int minY = this.level.getMinY();
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
				// the heightmap may point at the top block or at the air above it: accept either
				int surface = NO_WATER;
				if (chunk.getBlockState(pos.set(x, y, z)).getFluidState().is(FluidTags.WATER)) surface = y;
				else if (chunk.getBlockState(pos.set(x, y - 1, z)).getFluidState().is(FluidTags.WATER)) surface = y - 1;
				else {
					// water under a pier, an overhang or tree leaves: the column does not end in water, but the water
					// surface below still needs its waves and reflections
					surface = waterBelow(chunk, pos, x, y - 2, z, minY);
				}
				tops[256 + z * 16 + x] = surface;
				int lower = NO_WATER;
				if (surface != NO_WATER) {
					int yy = surface - 1;
					while (yy >= minY && chunk.getBlockState(pos.set(x, yy, z)).getFluidState().is(FluidTags.WATER)) yy--;
					lower = waterBelow(chunk, pos, x, yy, z, minY);
				}
				tops[512 + z * 16 + x] = lower;
				while (y >= minY && !roof(chunk.getBlockState(pos.set(x, y, z)))) y--;
				tops[z * 16 + x] = y + 1;
			}
		}
		this.columnTops.put(key, tops);
		return tops;
	}

	/**
	 * World Y of the first water at or below {@code from}, or NO_WATER. Further down than 24 blocks only through thin
	 * things (a bridge, a floating house), not through a hill with a wet cave inside.
	 */
	private static int waterBelow(LevelChunk chunk, BlockPos.MutableBlockPos pos, int x, int from, int z, int minY) {
		int solid = 0;
		for (int y = from; y >= minY && (y > from - 23 || solid <= 8); y--) {
			BlockState s = chunk.getBlockState(pos.set(x, y, z));
			if (s.getFluidState().is(FluidTags.WATER)) return y;
			if (roof(s)) solid++;
		}
		return NO_WATER;
	}

	/** Rebuilds the heightmap buffer around the current TLAS origin (relative Y). Old buffers are freed after in-flight frames. */
	private void updateHeights() {
		int n = (2 * RADIUS_CHUNKS + 1) * 16;
		long plane = (long) n * n * 4;
		GpuAlloc.Buf buf = this.alloc.create(plane * 3 + 4, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.UPLOAD, 16);
		int psx = this.originX >> 4, psz = this.originZ >> 4;
		int open = Integer.MIN_VALUE / 2; // unknown column: treat as open sky
		int wc = 0;
		for (int dz = -RADIUS_CHUNKS; dz <= RADIUS_CHUNKS; dz++) {
			for (int dx = -RADIUS_CHUNKS; dx <= RADIUS_CHUNKS; dx++) {
				int[] tops = columnTops(psx + dx, psz + dz);
				int bx = (dx + RADIUS_CHUNKS) * 16, bz = (dz + RADIUS_CHUNKS) * 16;
				for (int z = 0; z < 16; z++) {
					long row = buf.mapped + ((long) (bz + z) * n + bx) * 4;
					for (int x = 0; x < 16; x++) {
						MemoryUtil.memPutInt(row + x * 4L, tops == null ? open : tops[z * 16 + x] - this.originY);
						int water = tops == null ? NO_WATER : tops[256 + z * 16 + x];
						if (water != NO_WATER) wc++;
						MemoryUtil.memPutInt(row + plane + x * 4L, water == NO_WATER ? NO_WATER : water - this.originY);
						int lower = tops == null ? NO_WATER : tops[512 + z * 16 + x];
						MemoryUtil.memPutInt(row + plane * 2 + x * 4L, lower == NO_WATER ? NO_WATER : lower - this.originY);
					}
				}
			}
		}
		MemoryUtil.memPutInt(buf.mapped + plane * 3, this.level.getSeaLevel() - 1 - this.originY); // for the sea past the area
		buf.flush();
		GpuAlloc.Buf old = this.heights;
		if (old != null) RtContext.defer(old::free);
		this.heights = buf;
		this.heightsOriginY = this.originY;
		this.waterColumns = wc;
	}

	private static long colKey(int cx, int cz) {
		return ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
	}

	private void invalidateColumn(long sectionKey) {
		this.columnTops.remove(colKey(SectionPos.x(sectionKey), SectionPos.z(sectionKey)));
	}

	// ------------------------------------------------------------------ light sources

	/*
	 * Emissive blocks (torches, lanterns, glowstone, lava...) are collected while sections are meshed. Every time the
	 * TLAS origin moves or lights change, a grid of 8^3-block cells around the origin is rebuilt; each cell lists up
	 * to LIGHTS_PER_CELL lights that can reach it. GPU layout (ints): [cells * (1 + LIGHTS_PER_CELL)] grid
	 * (count, indices...), then per light 8 ints: x, y, z (floats, block centre relative to the origin), emission,
	 * r, g, b (floats), unused.
	 */
	public static final int LIGHT_CELL = 8;
	public static final int LIGHTS_PER_CELL = 8;
	public static final int LIGHT_GRID_Y = 16; // cells vertically, centred on the origin
	private static final int MAX_LIGHTS_PER_SECTION = 48;
	private static final int MAX_LIGHTS = 8192;
	private static final float[][] LIGHT_COLOURS = {
		{1.00f, 0.60f, 0.28f}, // 0 torch, fire, campfire, lantern
		{0.30f, 0.74f, 1.00f}, // 1 soul fire, soul torch, soul lantern
		{1.00f, 0.18f, 0.10f}, // 2 redstone torch, redstone ore
		{0.75f, 0.90f, 1.00f}, // 3 sea lantern, end rod, beacon, conduit
		{1.00f, 0.40f, 0.10f}, // 4 lava, magma
		{1.00f, 0.82f, 0.50f}, // 5 glowstone, shroomlight, redstone lamp, ochre froglight
		{0.42f, 1.00f, 0.52f}, // 6 copper torch and lantern (green flame)
		{0.72f, 0.36f, 1.00f}, // 7 amethyst, crying obsidian, respawn anchor, portals
		{0.32f, 0.95f, 0.85f}, // 8 sculk, glow lichen, sea pickle
		{1.00f, 0.70f, 0.40f}, // 9 candles, jack o'lantern
		{0.60f, 1.00f, 0.48f}, // 10 verdant froglight
		{1.00f, 0.58f, 0.88f}, // 11 pearlescent froglight
	};

	/** RGB of the light a block gives off (warm torch light when nothing more specific fits). */
	public static float[] lightColourOf(net.minecraft.world.level.block.Block b) {
		return PALETTE.get(lightColour(b));
	}

	/** {@link #LIGHT_COLOURS} plus the colours found in the textures of light sources from other mods. */
	private static final List<float[]> PALETTE = new ArrayList<>(List.of(LIGHT_COLOURS));
	private static final java.util.IdentityHashMap<net.minecraft.world.level.block.Block, Integer> COLOUR_CACHE = new java.util.IdentityHashMap<>();

	private static int lightColour(net.minecraft.world.level.block.Block block) {
		return COLOUR_CACHE.computeIfAbsent(block, b -> {
			if (net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b).getNamespace().equals("minecraft")) return colourIndex(b);
			// the name of a modded lamp says little, its texture shows the colour
			BlockState lit = b.defaultBlockState();
			for (BlockState st : b.getStateDefinition().getPossibleStates()) {
				if (st.getLightEmission() > lit.getLightEmission()) lit = st;
			}
			float[] c = GEOMETRY.lightTexture(lit);
			if (c == null || PALETTE.size() > 0xFFFF) return colourIndex(b);
			PALETTE.add(c);
			return PALETTE.size() - 1;
		});
	}

	private static int colourIndex(net.minecraft.world.level.block.Block b) {
		String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b).getPath();
		if (id.contains("soul")) return 1;
		if (id.contains("copper")) return 6;
		if (id.contains("redstone_lamp")) return 5;
		if (id.contains("redstone")) return 2;
		if (id.contains("sea_lantern") || id.contains("end_rod") || id.contains("beacon") || id.contains("conduit")) return 3;
		if (id.contains("lava") || id.contains("magma")) return 4;
		if (id.contains("amethyst") || id.contains("crying") || id.contains("respawn_anchor") || id.contains("portal") || id.contains("end_gateway")) return 7;
		if (id.contains("sculk") || id.contains("lichen") || id.contains("sea_pickle")) return 8;
		if (id.contains("verdant")) return 10;
		if (id.contains("pearlescent")) return 11;
		if (id.contains("candle") || id.contains("jack_o")) return 9;
		return id.contains("glowstone") || id.contains("shroomlight") || id.contains("froglight") || id.contains("lamp") ? 5 : 0;
	}
	private final Long2ObjectOpenHashMap<int[]> sectionLights = new Long2ObjectOpenHashMap<>();
	private boolean lightsDirty = true;
	private GpuAlloc.Buf lightsBuf;
	private int lightsOriginY = Integer.MIN_VALUE;
	private int lightTotal;

	private void setLights(long key, int[] lights) {
		int[] old = lights == null ? this.sectionLights.remove(key) : this.sectionLights.put(key, lights);
		if (old != null || lights != null) this.lightsDirty = true;
	}

	private void removeLights(long key) {
		if (this.sectionLights.remove(key) != null) this.lightsDirty = true;
	}

	private void updateLights() {
		this.lightsDirty = false;
		int n = (2 * RADIUS_CHUNKS + 1) * 16;
		int cellsXZ = n / LIGHT_CELL;
		int cells = cellsXZ * cellsXZ * LIGHT_GRID_Y;
		int stride = 1 + LIGHTS_PER_CELL;
		int[] grid = new int[cells * stride];
		float[] lightData = new float[MAX_LIGHTS * 8];
		int count = 0;
		int r = RADIUS_CHUNKS * 16;
		int yBase = -LIGHT_GRID_Y * LIGHT_CELL / 2;
		var it = this.sectionLights.long2ObjectEntrySet().fastIterator();
		while (it.hasNext() && count < MAX_LIGHTS) {
			var e = it.next();
			long key = e.getLongKey();
			int bx = (SectionPos.x(key) << 4) - this.originX, by = (SectionPos.y(key) << 4) - this.originY, bz = (SectionPos.z(key) << 4) - this.originZ;
			for (int packed : e.getValue()) {
				if (count >= MAX_LIGHTS) break;
				int lx = bx + (packed & 15), ly = by + (packed >> 4 & 15), lz = bz + (packed >> 8 & 15);
				int emission = packed >> 12 & 15;
				float[] c = PALETTE.get(packed >>> 16);
				float cx = lx + 0.5f, cy = ly + 0.5f, cz = lz + 0.5f;
				int gx0 = Math.floorDiv((int) Math.floor(cx - emission) + r, LIGHT_CELL), gx1 = Math.floorDiv((int) Math.floor(cx + emission) + r, LIGHT_CELL);
				int gz0 = Math.floorDiv((int) Math.floor(cz - emission) + r, LIGHT_CELL), gz1 = Math.floorDiv((int) Math.floor(cz + emission) + r, LIGHT_CELL);
				int gy0 = Math.floorDiv((int) Math.floor(cy - emission) - yBase, LIGHT_CELL), gy1 = Math.floorDiv((int) Math.floor(cy + emission) - yBase, LIGHT_CELL);
				if (gx1 < 0 || gz1 < 0 || gy1 < 0 || gx0 >= cellsXZ || gz0 >= cellsXZ || gy0 >= LIGHT_GRID_Y) continue;
				int index = count++;
				int o = index * 8;
				lightData[o] = cx; lightData[o + 1] = cy; lightData[o + 2] = cz; lightData[o + 3] = emission;
				lightData[o + 4] = c[0]; lightData[o + 5] = c[1]; lightData[o + 6] = c[2];
				for (int gy = Math.max(gy0, 0); gy <= Math.min(gy1, LIGHT_GRID_Y - 1); gy++) {
					for (int gz = Math.max(gz0, 0); gz <= Math.min(gz1, cellsXZ - 1); gz++) {
						for (int gx = Math.max(gx0, 0); gx <= Math.min(gx1, cellsXZ - 1); gx++) {
							int cell = ((gy * cellsXZ) + gz) * cellsXZ + gx;
							int base = cell * stride;
							int k = grid[base];
							if (k < LIGHTS_PER_CELL) {
								grid[base + 1 + k] = index;
								grid[base] = k + 1;
							} else {
								// full: replace the weakest light at the cell centre if this one is stronger there
								float ccx = gx * LIGHT_CELL - r + LIGHT_CELL / 2f, ccy = gy * LIGHT_CELL + yBase + LIGHT_CELL / 2f, ccz = gz * LIGHT_CELL - r + LIGHT_CELL / 2f;
								float mine = emission - dist(lightData, o, ccx, ccy, ccz);
								int worst = -1;
								float worstV = mine;
								for (int s = 0; s < LIGHTS_PER_CELL; s++) {
									int oo = grid[base + 1 + s] * 8;
									float v = lightData[oo + 3] - dist(lightData, oo, ccx, ccy, ccz);
									if (v < worstV) { worstV = v; worst = s; }
								}
								if (worst >= 0) grid[base + 1 + worst] = index;
							}
						}
					}
				}
			}
		}
		long bytes = (long) grid.length * 4 + (long) Math.max(count, 1) * 32;
		GpuAlloc.Buf buf = this.alloc.create(bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.UPLOAD, 16);
		MemoryUtil.memIntBuffer(buf.mapped, grid.length).put(grid);
		MemoryUtil.memFloatBuffer(buf.mapped + (long) grid.length * 4, count * 8).put(lightData, 0, count * 8);
		buf.flush();
		GpuAlloc.Buf old = this.lightsBuf;
		if (old != null) RtContext.defer(old::free);
		this.lightsBuf = buf;
		this.lightsOriginY = this.originY;
		this.lightTotal = count;
	}

	private static float dist(float[] d, int o, float x, float y, float z) {
		float dx = d[o] - x, dy = d[o + 1] - y, dz = d[o + 2] - z;
		return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
	}

	/** Per TLAS instance: device address (uint64) of the section's face material words, 0 for none. */
	public GpuAlloc.Buf materialTable() {
		return this.matTable;
	}

	/** Light grid + light list for the current origin, or null. */
	public GpuAlloc.Buf lights() {
		return this.lightsOriginY == this.originY && this.lightTotal > 0 ? this.lightsBuf : null;
	}

	// ------------------------------------------------------------------ frame access (client thread)

	/** Current TLAS handle, or 0 before the first build. */
	public long tlas() {
		return this.tlas;
	}

	public int originX() { return this.originX; }
	public int originY() { return this.originY; }
	public int originZ() { return this.originZ; }

	/** Sky-exposure heightmap ((2R+1)*16 squared ints, Y relative to the TLAS origin), or null. */
	public GpuAlloc.Buf heights() {
		return this.heightsOriginY == this.originY ? this.heights : null;
	}

	public static int radiusBlocks() {
		return RADIUS_CHUNKS * 16;
	}

	private LevelChunk getChunk(int cx, int cz) {
		if (this.level == null) return null;
		return (LevelChunk) this.level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
	}

	/** 0 = not loaded (treat as solid), 1 = empty/air section, 2 = section present (written to out[0]). */
	private int sectionAt(int sx, int sy, int sz, LevelChunkSection[] out) {
		int idx = sy - this.level.getMinSectionY();
		if (idx < 0) return 0; // below the world: closed
		if (idx >= this.level.getSectionsCount()) return 1; // above the world: open sky
		LevelChunk chunk = getChunk(sx, sz);
		if (chunk == null) return 0;
		LevelChunkSection s = chunk.getSections()[idx];
		if (s == null || s.hasOnlyAir()) return 1;
		out[0] = s;
		return 2;
	}

	private boolean[] snapshot(long key) {
		int sx = SectionPos.x(key), sy = SectionPos.y(key), sz = SectionPos.z(key);
		LevelChunkSection[] tmp = new LevelChunkSection[1];
		if (sectionAt(sx, sy, sz, tmp) != 2) return null;
		LevelChunkSection self = tmp[0];
		int[] lights = new int[MAX_LIGHTS_PER_SECTION];
		int lightCount = 0;
		boolean[] occ = new boolean[SectionMesher.P * SectionMesher.P * SectionMesher.P];
		boolean hasGlass = false;
		this.snapParts.clear();
		for (int y = 0; y < 16; y++)
			for (int z = 0; z < 16; z++)
				for (int x = 0; x < 16; x++) {
					BlockState bs = self.getBlockState(x, y, z);
					this.snapStates[(y * 16 + z) * 16 + x] = bs;
					int gc = glassColour(bs);
					if (gc != 0 && bs.getBlock() instanceof net.minecraft.world.level.block.CrossCollisionBlock) {
						gc |= SectionMesher.PANE
							| (bs.getValue(net.minecraft.world.level.block.CrossCollisionBlock.NORTH) ? SectionMesher.PANE_N : 0)
							| (bs.getValue(net.minecraft.world.level.block.CrossCollisionBlock.EAST) ? SectionMesher.PANE_E : 0)
							| (bs.getValue(net.minecraft.world.level.block.CrossCollisionBlock.SOUTH) ? SectionMesher.PANE_S : 0)
							| (bs.getValue(net.minecraft.world.level.block.CrossCollisionBlock.WEST) ? SectionMesher.PANE_W : 0);
					}
					this.snapGlass[(y * 16 + z) * 16 + x] = gc;
					hasGlass |= gc != 0;
					int kind = GEOMETRY.kind(bs);
					occ[SectionMesher.idx(x + 1, y + 1, z + 1)] = kind == BlockGeometry.CUBE;
					if (kind == BlockGeometry.PART) this.snapParts.add(x | y << 4 | z << 8);
					int e = bs.getLightEmission();
					if (e >= 7 && lightCount < MAX_LIGHTS_PER_SECTION) {
						lights[lightCount++] = x | y << 4 | z << 8 | e << 12 | lightColour(bs.getBlock()) << 16;
					}
				}
		setLights(key, lightCount == 0 ? null : java.util.Arrays.copyOf(lights, lightCount));
		this.snapHasGlass = hasGlass;

		// one-voxel border from the 6 face neighbours
		int[][] dirs = {{-1, 0, 0}, {1, 0, 0}, {0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}};
		for (int[] d : dirs) {
			int state = sectionAt(sx + d[0], sy + d[1], sz + d[2], tmp);
			for (int a = 0; a < 16; a++) {
				for (int b = 0; b < 16; b++) {
					int x, y, z, px, py, pz;
					if (d[0] != 0) { x = d[0] < 0 ? 15 : 0; y = a; z = b; px = d[0] < 0 ? 0 : 17; py = a + 1; pz = b + 1; }
					else if (d[1] != 0) { x = a; y = d[1] < 0 ? 15 : 0; z = b; px = a + 1; py = d[1] < 0 ? 0 : 17; pz = b + 1; }
					else { x = a; y = b; z = d[2] < 0 ? 15 : 0; px = a + 1; py = b + 1; pz = d[2] < 0 ? 0 : 17; }
					boolean v = switch (state) {
						case 0 -> true;
						case 1 -> false;
						default -> occludes(tmp[0].getBlockState(x, y, z));
					};
					occ[SectionMesher.idx(px, py, pz)] = v;
				}
			}
		}
		return occ;
	}

	// ------------------------------------------------------------------ PBR face materials

	private static final net.minecraft.core.Direction[] FACE_DIRS = {
		net.minecraft.core.Direction.WEST, net.minecraft.core.Direction.EAST, net.minecraft.core.Direction.DOWN,
		net.minecraft.core.Direction.UP, net.minecraft.core.Direction.NORTH, net.minecraft.core.Direction.SOUTH};
	private final net.minecraft.util.RandomSource modelRandom = net.minecraft.util.RandomSource.create();
	private final List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart> modelParts = new ArrayList<>();
	private static final int FACE_WORDS = 3;

	/**
	 * {@link #FACE_WORDS} words per mesh face. The second: its texture ({@link BlockGeometry#faceSprite}); the third: its
	 * tint, with the block's light level in bits 24..27. The first: bits 16..18 its direction + 1 (0: slanted), for the normal at a ray's hit point; bit 31 set when the face has LabPBR maps, bits 0..11 the texture array layer, bits 12..14
	 * how the face's (s, t) maps to the texture's (u, v): bit 12 swaps s and t, bit 13 flips u, bit 14 flips v.
	 * (s, t) are the in-block coordinates along the face plane: X faces (z, y), Y faces (x, z), Z faces (x, y).
	 * The model is looked up with the same random seed as the chunk renderer, so random rotations match.
	 */
	private int[] faceMaterials(long key, SectionMesher.Mesh mesh) {
		boolean pbr = PbrMaterials.current().count() > 0;
		var models = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
		int count = mesh.faces().length;
		int[] out = new int[count * FACE_WORDS];
		int bx = SectionPos.x(key) << 4, by = SectionPos.y(key) << 4, bz = SectionPos.z(key) << 4;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		int lastVoxel = -1;
		for (int i = 0; i < count; i++) {
			int packed = mesh.faces()[i];
			int voxel = packed & 0xFFF;
			int f = packed >> 12 & 7;
			int dir = (f + 1 & 7) << 16;
			int x = voxel & 15, y = voxel >> 4 & 15, z = voxel >> 8 & 15;
			BlockState bs = this.snapStates[(y * 16 + z) * 16 + x];
			out[i * FACE_WORDS + 1] = GEOMETRY.faceSprite(bs, f);
			out[i * FACE_WORDS + 2] = GEOMETRY.faceTint(bs, f, this.level, pos.set(bx + x, by + y, bz + z)) | bs.getLightEmission() << 24;
			if (!pbr || (packed & BlockGeometry.PART_FACE) != 0) {
				out[i * FACE_WORDS] = dir;
				continue;
			}
			if (voxel != lastVoxel) {
				lastVoxel = voxel;
				pos.set(bx + x, by + y, bz + z);
				this.modelParts.clear();
				this.modelRandom.setSeed(bs.getSeed(pos));
				try {
					models.get(bs).collectParts(this.modelRandom, this.modelParts);
				} catch (RuntimeException e) {
					this.modelParts.clear();
				}
			}
			int m = 0;
			for (var part : this.modelParts) {
				for (var quad : part.getQuads(FACE_DIRS[f])) {
					m = quadMaterial(quad, f);
					if (m != 0) break;
				}
				if (m != 0) break;
			}
			out[i * FACE_WORDS] = m | dir;
		}
		return out;
	}

	private static int quadMaterial(net.minecraft.client.resources.model.geometry.BakedQuad quad, int f) {
		var sprite = quad.materialInfo().sprite();
		int layer = PbrMaterials.layerOf(sprite);
		if (layer == 0) return 0;
		float du = sprite.getU1() - sprite.getU0(), dv = sprite.getV1() - sprite.getV0();
		if (du == 0f || dv == 0f) return 0;
		float[] s = new float[4], t = new float[4], u = new float[4], v = new float[4];
		float smin = 9, smax = -9, tmin = 9, tmax = -9;
		for (int k = 0; k < 4; k++) {
			org.joml.Vector3fc p = quad.position(k);
			int axis = f >> 1;
			s[k] = axis == 0 ? p.z() : p.x();
			t[k] = axis == 1 ? p.z() : p.y();
			long uv = quad.packedUV(k);
			u[k] = (net.minecraft.client.model.geom.builders.UVPair.unpackU(uv) - sprite.getU0()) / du;
			v[k] = (net.minecraft.client.model.geom.builders.UVPair.unpackV(uv) - sprite.getV0()) / dv;
			smin = Math.min(smin, s[k]); smax = Math.max(smax, s[k]);
			tmin = Math.min(tmin, t[k]); tmax = Math.max(tmax, t[k]);
		}
		if (smin > 0.01f || tmin > 0.01f || smax < 0.99f || tmax < 0.99f) return 0; // not a full face
		for (int op = 0; op < 8; op++) {
			boolean ok = true;
			for (int k = 0; k < 4 && ok; k++) {
				float a = (op & 1) != 0 ? t[k] : s[k], b = (op & 1) != 0 ? s[k] : t[k];
				if ((op & 2) != 0) a = 1f - a;
				if ((op & 4) != 0) b = 1f - b;
				ok = Math.abs(a - u[k]) < 0.05f && Math.abs(b - v[k]) < 0.05f;
			}
			if (ok) return 0x80000000 | (layer - 1) | op << 12;
		}
		return 0;
	}

	/** Expected probe result: distance from the eye straight down to the top of the first occluding block. */
	private double cpuDistanceDown(Vec3 eye) {
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		int x = (int) Math.floor(eye.x), z = (int) Math.floor(eye.z);
		int startY = (int) Math.floor(eye.y);
		for (int y = startY; y >= this.level.getMinY(); y--) {
			pos.set(x, y, z);
			int kind = GEOMETRY.kind(this.level.getBlockState(pos));
			if (kind == BlockGeometry.PART) return Double.NaN; // its exact height is the model's business
			if (kind == BlockGeometry.CUBE) {
				double t = eye.y - (y + 1);
				return t <= 400 ? Math.max(0, t) : -1;
			}
		}
		return -1;
	}

	// ------------------------------------------------------------------ housekeeping

	private void evictFar(int psx, int psz) {
		int limit = RADIUS_CHUNKS + 2;
		LongArrayList far = new LongArrayList();
		for (long key : this.sections.keySet()) {
			if (Math.abs(SectionPos.x(key) - psx) > limit || Math.abs(SectionPos.z(key) - psz) > limit) far.add(key);
		}
		for (long key : this.glassSections.keySet()) {
			if (!this.sections.containsKey(key) && (Math.abs(SectionPos.x(key) - psx) > limit || Math.abs(SectionPos.z(key) - psz) > limit)) far.add(key);
		}
		for (long key : far) {
			destroySection(this.sections.remove(key));
			destroySection(this.glassSections.remove(key));
			removeLights(key);
			this.dirty.add(key); // rebuild if the player comes back
		}
	}

	private void destroySection(SectionAS s) {
		if (s == null) return;
		this.totalTriangles -= s.triangles;
		VkDevice d = this.dev;
		RtContext.defer(() -> {
			vkDestroyAccelerationStructureKHR(d, s.blas, null);
			s.storage.free();
			if (s.mats != null) s.mats.free();
		});
	}

	private void waitIdle() {
		if (this.inFlight) {
			vkWaitForFences(this.dev, this.fence, true, Long.MAX_VALUE);
			finishBatch();
		}
	}

	private void resetWorld() {
		waitIdle();
		for (SectionAS s : this.sections.values()) destroySection(s);
		this.sections.clear();
		for (SectionAS s : this.glassSections.values()) destroySection(s);
		this.glassSections.clear();
		this.dirty.clear();
		this.pendingRemove.clear();
		this.columnTops.clear();
		this.sectionLights.clear();
		this.lightsDirty = true;
		this.instanceCount = 0;
		this.totalTriangles = 0;
	}

	@Override
	public void close() {
		resetWorld();
		if (this.tlas != 0) vkDestroyAccelerationStructureKHR(this.dev, this.tlas, null);
		if (this.tlasBuf != null) this.tlasBuf.free();
		if (this.instBuf != null) this.instBuf.free();
		if (this.heights != null) this.heights.free();
		if (this.lightsBuf != null) this.lightsBuf.free();
		if (this.matTable != null) this.matTable.free();
		this.probe.close();
		vkDestroyFence(this.dev, this.fence, null);
		vkDestroyCommandPool(this.dev, this.cmdPool, null);
		this.alloc.close();
	}

	private long createAs(MemoryStack stack, GpuAlloc.Buf storage, int type) {
		LongBuffer lb = stack.mallocLong(1);
		check(vkCreateAccelerationStructureKHR(this.dev, VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
			.buffer(storage.buffer).offset(0).size(storage.size).type(type), null, lb), "vkCreateAccelerationStructureKHR");
		return lb.get(0);
	}

	private static int dist2(long key, int psx, int psy, int psz) {
		int dx = SectionPos.x(key) - psx, dy = SectionPos.y(key) - psy, dz = SectionPos.z(key) - psz;
		return dx * dx + dy * dy * 4 + dz * dz;
	}

	private static long alignUp(long v, long a) {
		return (v + a - 1) / a * a;
	}

	/** Minimal local helpers (keeps us independent of Mth method renames). */
	private static final class Mth {
		static int floorDiv(double blockCoord) {
			return (int) Math.floor(blockCoord) >> 4;
		}
	}
}
