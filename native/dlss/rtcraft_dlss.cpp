// RTCraft DLSS bridge: a tiny C ABI over the NVIDIA NGX Vulkan API, called from Java through the FFM API.
// Build with native/dlss/build.cmd (needs MSVC, the Windows SDK, Vulkan-Headers and the DLSS SDK).
#include <vulkan/vulkan.h>
#include <cstring>
#include <cwchar>
#include <string>

#include "nvsdk_ngx_vk.h"
#include "nvsdk_ngx_helpers.h"
#include "nvsdk_ngx_helpers_vk.h"

#define EXPORT extern "C" __declspec(dllexport)

static NVSDK_NGX_Parameter *g_params = nullptr;
static NVSDK_NGX_Handle *g_feature = nullptr;
static VkDevice g_device = VK_NULL_HANDLE;
static bool g_ready = false;
// NGX may keep the paths it is given: keep them alive for the whole process
static std::wstring g_dataPath, g_dllDir;
static const wchar_t *g_paths[1];
static NVSDK_NGX_FeatureCommonInfo g_info;

static int code(NVSDK_NGX_Result r) { return NVSDK_NGX_SUCCEED(r) ? 0 : (int)r; }

/** Writes the device extensions NGX needs, newline separated, into out. Returns the count, or a negative error. */
EXPORT int rtdlss_required_device_extensions(char *out, int cap) {
	unsigned int ic = 0, dc = 0;
	const char **ie = nullptr, **de = nullptr;
	if (NVSDK_NGX_FAILED(NVSDK_NGX_VULKAN_RequiredExtensions(&ic, &ie, &dc, &de))) return -1;
	std::string s;
	for (unsigned int i = 0; i < dc; i++) { s += de[i]; s += '\n'; }
	if ((int)s.size() + 1 > cap) return -2;
	std::memcpy(out, s.c_str(), s.size() + 1);
	return (int)dc;
}

/** Same for instance extensions. */
EXPORT int rtdlss_required_instance_extensions(char *out, int cap) {
	unsigned int ic = 0, dc = 0;
	const char **ie = nullptr, **de = nullptr;
	if (NVSDK_NGX_FAILED(NVSDK_NGX_VULKAN_RequiredExtensions(&ic, &ie, &dc, &de))) return -1;
	std::string s;
	for (unsigned int i = 0; i < ic; i++) { s += ie[i]; s += '\n'; }
	if ((int)s.size() + 1 > cap) return -2;
	std::memcpy(out, s.c_str(), s.size() + 1);
	return (int)ic;
}

/**
 * Initialises NGX on the game's Vulkan device and checks that DLSS Super Resolution is available.
 * Returns 0 when DLSS can be used; otherwise an NGX result code, or 1 = not available, 2 = driver too old.
 */
EXPORT int rtdlss_init(void *instance, void *physicalDevice, void *device, void *gipa, void *gdpa,
		const wchar_t *dataPath, const wchar_t *dllDir) {
	g_dataPath = dataPath ? dataPath : L".";
	g_dllDir = dllDir ? dllDir : L"";
	g_paths[0] = g_dllDir.c_str();
	g_info = {};
	g_info.PathListInfo.Path = g_paths;
	g_info.PathListInfo.Length = g_dllDir.empty() ? 0 : 1;
	g_info.LoggingInfo.LoggingCallback = nullptr;
	g_info.LoggingInfo.MinimumLoggingLevel = NVSDK_NGX_LOGGING_LEVEL_OFF;
	NVSDK_NGX_Result r = NVSDK_NGX_VULKAN_Init_with_ProjectID(
		"a7f3c1d2-5e8b-4f60-9c2a-1b3d5e7f9a0c", NVSDK_NGX_ENGINE_TYPE_CUSTOM, "1.0", g_dataPath.c_str(),
		(VkInstance)instance, (VkPhysicalDevice)physicalDevice, (VkDevice)device,
		(PFN_vkGetInstanceProcAddr)gipa, (PFN_vkGetDeviceProcAddr)gdpa, &g_info);
	if (NVSDK_NGX_FAILED(r)) return (int)r;
	g_device = (VkDevice)device;
	r = NVSDK_NGX_VULKAN_GetCapabilityParameters(&g_params);
	if (NVSDK_NGX_FAILED(r)) { NVSDK_NGX_VULKAN_Shutdown1(g_device); return (int)r; }
	int needsDriver = 0, available = 0;
	NVSDK_NGX_Parameter_GetI(g_params, NVSDK_NGX_Parameter_SuperSampling_NeedsUpdatedDriver, &needsDriver);
	NVSDK_NGX_Parameter_GetI(g_params, NVSDK_NGX_Parameter_SuperSampling_Available, &available);
	if (needsDriver) return 2;
	if (!available) return 1;
	g_ready = true;
	return 0;
}

/** The render size DLSS wants for an output size and quality mode (0 perf, 1 balanced, 2 quality, 3 ultra perf, 5 DLAA). */
EXPORT int rtdlss_optimal(int outW, int outH, int quality, int *renderW, int *renderH) {
	if (!g_ready) return -1;
	unsigned int w = 0, h = 0, maxW, maxH, minW, minH;
	float sharp = 0.f;
	NVSDK_NGX_Result r = NGX_DLSS_GET_OPTIMAL_SETTINGS(g_params, (unsigned)outW, (unsigned)outH,
		(NVSDK_NGX_PerfQuality_Value)quality, &w, &h, &maxW, &maxH, &minW, &minH, &sharp);
	if (NVSDK_NGX_FAILED(r)) return (int)r;
	if (w == 0 || h == 0) return -2;
	*renderW = (int)w;
	*renderH = (int)h;
	return 0;
}

/** Releases the current DLSS feature (call after the GPU is idle). */
EXPORT void rtdlss_release() {
	if (g_feature) { NVSDK_NGX_VULKAN_ReleaseFeature(g_feature); g_feature = nullptr; }
}

/** Creates the DLSS feature, recording its setup into cmd. flags are NVSDK_NGX_DLSS_Feature_Flags. */
EXPORT int rtdlss_create(void *cmd, int renderW, int renderH, int outW, int outH, int quality, int flags) {
	if (!g_ready) return -1;
	rtdlss_release();
	NVSDK_NGX_DLSS_Create_Params p = {};
	p.Feature.InWidth = (unsigned)renderW;
	p.Feature.InHeight = (unsigned)renderH;
	p.Feature.InTargetWidth = (unsigned)outW;
	p.Feature.InTargetHeight = (unsigned)outH;
	p.Feature.InPerfQualityValue = (NVSDK_NGX_PerfQuality_Value)quality;
	p.InFeatureCreateFlags = flags;
	// always the newest transformer models of this DLSS build (310.x / DLSS 4.5): K for DLAA, Quality and
	// Balanced, M for Performance, L for Ultra Performance; never the old CNN presets
	NVSDK_NGX_Parameter_SetUI(g_params, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_DLAA, NVSDK_NGX_DLSS_Hint_Render_Preset_K);
	NVSDK_NGX_Parameter_SetUI(g_params, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Quality, NVSDK_NGX_DLSS_Hint_Render_Preset_K);
	NVSDK_NGX_Parameter_SetUI(g_params, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Balanced, NVSDK_NGX_DLSS_Hint_Render_Preset_K);
	NVSDK_NGX_Parameter_SetUI(g_params, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Performance, NVSDK_NGX_DLSS_Hint_Render_Preset_M);
	NVSDK_NGX_Parameter_SetUI(g_params, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_UltraPerformance, NVSDK_NGX_DLSS_Hint_Render_Preset_L);
	return code(NGX_VULKAN_CREATE_DLSS_EXT1(g_device, (VkCommandBuffer)cmd, 1, 1, &g_feature, g_params, &p));
}

static NVSDK_NGX_Resource_VK res(long long image, long long view, int format, int w, int h, bool depth, bool rw) {
	VkImageSubresourceRange range = {};
	range.aspectMask = depth ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT;
	range.levelCount = 1;
	range.layerCount = 1;
	return NVSDK_NGX_Create_ImageView_Resource_VK((VkImageView)view, (VkImage)image, range, (VkFormat)format,
		(unsigned)w, (unsigned)h, rw);
}

/** Records the DLSS evaluation into cmd. All images must be in VK_IMAGE_LAYOUT_GENERAL. */
EXPORT int rtdlss_evaluate(void *cmd,
		long long colorImg, long long colorView, int colorFmt,
		long long depthImg, long long depthView, int depthFmt,
		long long mvImg, long long mvView, int mvFmt,
		long long biasImg, long long biasView, int biasFmt,
		long long outImg, long long outView, int outFmt,
		int renderW, int renderH, int outW, int outH,
		float jitterX, float jitterY, float mvScaleX, float mvScaleY, int reset, float frameMs) {
	if (!g_ready || !g_feature) return -1;
	NVSDK_NGX_Resource_VK color = res(colorImg, colorView, colorFmt, renderW, renderH, false, false);
	NVSDK_NGX_Resource_VK depth = res(depthImg, depthView, depthFmt, renderW, renderH, true, false);
	NVSDK_NGX_Resource_VK mv = res(mvImg, mvView, mvFmt, renderW, renderH, false, false);
	NVSDK_NGX_Resource_VK out = res(outImg, outView, outFmt, outW, outH, false, true);
	// optional: 1 where DLSS should trust this frame over its history (particles, things seen through glass)
	NVSDK_NGX_Resource_VK bias = {};
	if (biasView) bias = res(biasImg, biasView, biasFmt, renderW, renderH, false, false);
	NVSDK_NGX_VK_DLSS_Eval_Params e = {};
	e.Feature.pInColor = &color;
	e.Feature.pInOutput = &out;
	e.pInDepth = &depth;
	e.pInMotionVectors = &mv;
	if (biasView) e.pInBiasCurrentColorMask = &bias;
	e.InJitterOffsetX = jitterX;
	e.InJitterOffsetY = jitterY;
	e.InRenderSubrectDimensions.Width = (unsigned)renderW;
	e.InRenderSubrectDimensions.Height = (unsigned)renderH;
	e.InReset = reset;
	e.InMVScaleX = mvScaleX;
	e.InMVScaleY = mvScaleY;
	e.InPreExposure = 1.0f;
	e.InExposureScale = 1.0f;
	e.InFrameTimeDeltaInMsec = frameMs;
	return code(NGX_VULKAN_EVALUATE_DLSS_EXT((VkCommandBuffer)cmd, g_feature, g_params, &e));
}

EXPORT void rtdlss_shutdown() {
	rtdlss_release();
	if (g_params) { NVSDK_NGX_VULKAN_DestroyParameters(g_params); g_params = nullptr; }
	if (g_device) { NVSDK_NGX_VULKAN_Shutdown1(g_device); g_device = VK_NULL_HANDLE; }
	g_ready = false;
}
