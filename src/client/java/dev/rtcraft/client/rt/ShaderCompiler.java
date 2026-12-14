package dev.rtcraft.client.rt;

import static org.lwjgl.util.shaderc.Shaderc.*;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryUtil;

/** GLSL -> SPIR-V using the shaderc library that ships with Minecraft 26.4. */
public final class ShaderCompiler {
	/** Returns a SPIR-V buffer allocated with memAlloc; caller frees it with MemoryUtil.memFree. */
	public static ByteBuffer compileCompute(String name, String source) {
		long compiler = shaderc_compiler_initialize();
		long options = shaderc_compile_options_initialize();
		try {
			shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
			shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_4);
			shaderc_compile_options_set_optimization_level(options, shaderc_optimization_level_performance);
			long result = shaderc_compile_into_spv(compiler, source, shaderc_compute_shader, name, "main", options);
			try {
				if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success) {
					throw new IllegalStateException("Shader " + name + " failed to compile:\n" + shaderc_result_get_error_message(result));
				}
				ByteBuffer spirv = shaderc_result_get_bytes(result);
				ByteBuffer copy = MemoryUtil.memAlloc(spirv.remaining());
				copy.put(spirv).flip();
				return copy;
			} finally {
				shaderc_result_release(result);
			}
		} finally {
			shaderc_compile_options_release(options);
			shaderc_compiler_release(compiler);
		}
	}

	private ShaderCompiler() {}
}
