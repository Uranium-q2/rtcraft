package dev.rtcraft.client.rt;

import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;

/**
 * Turns a padded 18x18x18 occupancy grid (16^3 section + one voxel border from the neighbours)
 * into the exposed cube faces of the section, in section-local coordinates 0..16.
 */
public final class SectionMesher {
	public static final int P = 18;

	public static int idx(int x, int y, int z) {
		return (y * P + z) * P + x;
	}

	/** faces: one entry per quad (= triangles 2i, 2i+1), packed x | y << 4 | z << 8 | face << 12. */
	public record Mesh(float[] vertices, int[] indices, int[] faces) {
		public int triangleCount() {
			return this.indices.length / 3;
		}

		public int vertexCount() {
			return this.vertices.length / 3;
		}
	}

	// face directions: -X, +X, -Y, +Y, -Z, +Z
	private static final int[][] DIR = {{-1, 0, 0}, {1, 0, 0}, {0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}};
	// 4 corners per face, as offsets inside the unit cube
	private static final int[][][] CORNERS = {
		{{0, 0, 0}, {0, 0, 1}, {0, 1, 1}, {0, 1, 0}},
		{{1, 0, 0}, {1, 1, 0}, {1, 1, 1}, {1, 0, 1}},
		{{0, 0, 0}, {1, 0, 0}, {1, 0, 1}, {0, 0, 1}},
		{{0, 1, 0}, {0, 1, 1}, {1, 1, 1}, {1, 1, 0}},
		{{0, 0, 0}, {0, 1, 0}, {1, 1, 0}, {1, 0, 0}},
		{{0, 0, 1}, {1, 0, 1}, {1, 1, 1}, {0, 1, 1}},
	};

	/** @param solid padded occupancy, index with {@link #idx}; section voxel (x,y,z) is at (x+1,y+1,z+1). */
	public static Mesh mesh(boolean[] solid) {
		FloatArrayList v = new FloatArrayList();
		IntArrayList ix = new IntArrayList();
		IntArrayList fc = new IntArrayList();
		for (int y = 0; y < 16; y++) {
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					if (!solid[idx(x + 1, y + 1, z + 1)]) continue;
					for (int f = 0; f < 6; f++) {
						int[] d = DIR[f];
						if (solid[idx(x + 1 + d[0], y + 1 + d[1], z + 1 + d[2])]) continue;
						int base = v.size() / 3;
						for (int[] c : CORNERS[f]) {
							v.add(x + c[0]);
							v.add(y + c[1]);
							v.add(z + c[2]);
						}
						ix.add(base); ix.add(base + 1); ix.add(base + 2);
						ix.add(base); ix.add(base + 2); ix.add(base + 3);
						fc.add(x | y << 4 | z << 8 | f << 12);
					}
				}
			}
		}
		return new Mesh(v.toFloatArray(), ix.toIntArray(), fc.toIntArray());
	}

	/**
	 * Faces of the glass blocks (glass[x + 16 * (z + 16 * y)] != 0) that face neither other glass nor a solid block:
	 * one face where light enters a glass volume and one where it leaves.
	 */
	public static Mesh meshGlass(int[] glass, boolean[] solid) {
		FloatArrayList v = new FloatArrayList();
		IntArrayList ix = new IntArrayList();
		IntArrayList fc = new IntArrayList();
		for (int y = 0; y < 16; y++) {
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					if (glass[(y * 16 + z) * 16 + x] == 0) continue;
					for (int f = 0; f < 6; f++) {
						int[] d = DIR[f];
						int nx = x + d[0], ny = y + d[1], nz = z + d[2];
						if (solid[idx(nx + 1, ny + 1, nz + 1)]) continue;
						boolean inside = nx >= 0 && ny >= 0 && nz >= 0 && nx < 16 && ny < 16 && nz < 16;
						if (inside && glass[(ny * 16 + nz) * 16 + nx] == glass[(y * 16 + z) * 16 + x]) continue;
						int base = v.size() / 3;
						for (int[] c : CORNERS[f]) {
							v.add(x + c[0]);
							v.add(y + c[1]);
							v.add(z + c[2]);
						}
						ix.add(base); ix.add(base + 1); ix.add(base + 2);
						ix.add(base); ix.add(base + 2); ix.add(base + 3);
						fc.add(x | y << 4 | z << 8 | f << 12);
					}
				}
			}
		}
		return new Mesh(v.toFloatArray(), ix.toIntArray(), fc.toIntArray());
	}

	private SectionMesher() {}
}
