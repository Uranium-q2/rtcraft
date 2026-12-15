package net.irisshaders.iris.api.v0;

/** Stand-in for Iris's API in the capture run: lets the test say that another shader pack is on. */
public final class IrisApi {
	private static final IrisApi INSTANCE = new IrisApi();
	public static volatile boolean packInUse;

	public static IrisApi getInstance() {
		return INSTANCE;
	}

	public boolean isShaderPackInUse() {
		return packInUse;
	}
}
