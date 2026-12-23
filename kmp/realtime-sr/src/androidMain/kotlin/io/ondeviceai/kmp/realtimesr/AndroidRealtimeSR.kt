/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.realtimesr

import android.app.ActivityManager
import android.content.Context
import android.content.res.AssetManager
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLES31
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.UnavailableReason

/** Android 平台实现：探测设备是否支持 OpenGL ES 3.1，返回 CuNNy / Spatial 着色器及系统后端状态。 */
actual fun probeRealtimeSRCapabilities(context: OnDeviceAIContext): List<CapabilityBackendInfo> {
    val gles31Supported = supportsGles31(context.applicationContext)
    val shaderStatus = if (gles31Supported) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE
    val shaderReason = if (gles31Supported) null else UnavailableReason.UNSUPPORTED_DEVICE
    val vulkanSupported = VulkanSrNative.isSupported()
    return listOf(
        CapabilityBackendInfo(
            backendId = RealtimeSRBackends.CUNNY,
            engineFamily = RealtimeSRBackends.FAMILY_CUNNY,
            kind = CapabilityProviderKind.SHADER,
            status = shaderStatus,
            unavailableReason = shaderReason,
            minimumOS = "26",
            offline = true,
        ),
        CapabilityBackendInfo(
            backendId = RealtimeSRBackends.SPATIAL,
            engineFamily = RealtimeSRBackends.FAMILY_SPATIAL,
            kind = CapabilityProviderKind.SHADER,
            status = shaderStatus,
            unavailableReason = shaderReason,
            minimumOS = "26",
            offline = true,
        ),
        CapabilityBackendInfo(
            backendId = RealtimeSRBackends.VULKAN,
            engineFamily = RealtimeSRBackends.FAMILY_VULKAN,
            kind = CapabilityProviderKind.SHADER,
            status = if (vulkanSupported) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
            unavailableReason = if (vulkanSupported) null else UnavailableReason.UNSUPPORTED_DEVICE,
            minimumOS = "26",
            offline = true,
        ),
        CapabilityBackendInfo(
            backendId = RealtimeSRBackends.SYSTEM,
            engineFamily = RealtimeSRBackends.FAMILY_SYSTEM,
            kind = CapabilityProviderKind.SYSTEM,
            status = CapabilityStatus.UNAVAILABLE,
            unavailableReason = UnavailableReason.BACKEND_NOT_LINKED,
            minimumOS = "26",
            offline = true,
        ),
    )
}

private fun supportsGles31(context: Context): Boolean {
    val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
    return manager.deviceConfigurationInfo.reqGlEsVersion >= 0x30001
}

/**
 * 可复用的 OpenGL ES 3.1 计算着色器引擎，支持 CuNNy 2× 与 Spatial 2× 实时超分。
 * 着色器资产已随 `io.ondeviceai:kmp-realtime-sr` AAR 内置在 `assets/odai-sr/` 目录下。
 *
 * @param assets Android [AssetManager]，用于读取着色器源码。
 * @param spatialOnly 为 `true` 时仅加载单阶段 Spatial 2× 着色器；否则加载三阶段 CuNNy 2×。
 * @param assetPrefix 着色器资产目录前缀，默认 `"odai-sr"`。
 */
class GlesCuNNyShaderEngine(
    private val assets: AssetManager,
    private val spatialOnly: Boolean = false,
    private val assetPrefix: String = "odai-sr",
) : AutoCloseable {
    /** 使用 [OnDeviceAIContext] 的应用资产目录创建着色器引擎。 */
    constructor(context: OnDeviceAIContext, spatialOnly: Boolean = false) :
        this(context.applicationContext.assets, spatialOnly)

    private var width = 0
    private var height = 0
    private var programs = IntArray(0)
    private var textures = IntArray(0)
    private var sampler = 0
    private var inputLocations = IntArray(0)
    private var baseLocations = IntArray(0)

    /**
     * 在当前 EGL 上下文中编译着色器并分配中间/输出 `RGBA16F` 纹理。
     * 调用前需先绑定有效的 GLES 3.1 上下文。
     *
     * @param width 输入帧宽度（像素），必须大于 0。
     * @param height 输入帧高度（像素），必须大于 0。
     */
    fun prepare(width: Int, height: Int) = prepare(width, height, allocateOutputTexture = true)

    internal fun prepare(width: Int, height: Int, allocateOutputTexture: Boolean) {
        close()
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        checkGl("prepare start")
        val major = IntArray(1)
        val minor = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION, major, 0)
        GLES30.glGetIntegerv(GLES30.GL_MINOR_VERSION, minor, 0)
        checkGl("query GLES version")
        check(major[0] > 3 || (major[0] == 3 && minor[0] >= 1)) { "OpenGL ES 3.1 is required" }

        val limits = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, limits, 0)
        val maxTexture = limits[0]
        GLES31.glGetIntegerv(GLES31.GL_MAX_IMAGE_UNITS, limits, 0)
        checkGl("query GLES capabilities")
        check(limits[0] >= 1) { "At least one image unit is required" }
        check(width <= maxTexture / 2 && height <= maxTexture / 2) {
            "Image dimensions exceed RGBA16F texture size limit ($maxTexture)"
        }
        val groups = IntArray(1)
        GLES31.glGetIntegeri_v(GLES31.GL_MAX_COMPUTE_WORK_GROUP_COUNT, 0, groups, 0)
        val maxGroupsX = groups[0]
        GLES31.glGetIntegeri_v(GLES31.GL_MAX_COMPUTE_WORK_GROUP_COUNT, 1, groups, 0)
        checkGl("query compute limits")
        check((width + 7) / 8 <= maxGroupsX && (height + 7) / 8 <= groups[0]) {
            "Image dimensions exceed compute work-group limits"
        }

        val stageCount = if (spatialOnly) 1 else 3
        val newPrograms = IntArray(stageCount)
        val newTextures = IntArray(stageCount)
        var newSampler = 0
        try {
            if (spatialOnly) {
                newPrograms[0] = loadProgram("$assetPrefix/spatial.comp")
                if (allocateOutputTexture) {
                    newTextures[0] = createTexture(width * 2, height * 2)
                }
            } else {
                for (i in 0..2) newPrograms[i] = loadProgram("$assetPrefix/cunny$i.comp")
                newTextures[0] = createTexture(width * 2, height)
                newTextures[1] = createTexture(width * 2, height)
                if (allocateOutputTexture) {
                    newTextures[2] = createTexture(width * 2, height * 2)
                }
            }
            newSampler = IntArray(1).also { GLES30.glGenSamplers(1, it, 0) }[0]
            checkGl("create sampler")
            check(newSampler != 0) { "Could not create texture sampler" }
            GLES30.glSamplerParameteri(newSampler, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glSamplerParameteri(newSampler, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glSamplerParameteri(newSampler, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glSamplerParameteri(newSampler, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            val inputs = IntArray(stageCount)
            val bases = IntArray(stageCount)
            if (spatialOnly) {
                inputs[0] = GLES20.glGetUniformLocation(newPrograms[0], "uInput")
                check(inputs[0] >= 0) { "Shader $assetPrefix/spatial.comp must declare uInput" }
            } else {
                for (i in 0..2) {
                    inputs[i] = GLES20.glGetUniformLocation(newPrograms[i], "uInput")
                    bases[i] = GLES20.glGetUniformLocation(newPrograms[i], "uBase")
                    check(inputs[i] >= 0 && (i != 2 || bases[i] >= 0)) {
                        "Shader $assetPrefix/cunny$i.comp must declare uInput and uBase"
                    }
                }
            }
            checkGl("prepare shaders and textures")
            this.width = width
            this.height = height
            programs = newPrograms
            textures = newTextures
            sampler = newSampler
            inputLocations = inputs
            baseLocations = bases
        } catch (e: Exception) {
            newPrograms.forEach { if (it != 0) GLES20.glDeleteProgram(it) }
            newTextures.forEach { if (it != 0) GLES30.glDeleteTextures(1, intArrayOf(it), 0) }
            if (newSampler != 0) GLES30.glDeleteSamplers(1, intArrayOf(newSampler), 0)
            throw e
        }
    }

    /**
     * 对输入 RGBA 2D 纹理执行超分计算管线。
     *
     * @param rgbTex 有效输入 OpenGL 纹理句柄。
     * @return 输出的 2× 放大 `RGBA16F` 纹理句柄。
     */
    fun dispatch(rgbTex: Int): Int = dispatch(rgbTex, outputTex = 0)

    internal fun dispatch(rgbTex: Int, outputTex: Int): Int {
        require(rgbTex != 0) { "Input texture must be valid" }
        if (spatialOnly) {
            check(programs.size == 1 && textures.size == 1) { "Call prepare before dispatch" }
            val target = if (outputTex != 0) outputTex else textures[0]
            check(target != 0) { "Output texture is required when prepared without an internal output texture" }
            GLES20.glUseProgram(programs[0])
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rgbTex)
            GLES30.glBindSampler(0, sampler)
            GLES20.glUniform1i(inputLocations[0], 0)
            GLES31.glBindImageTexture(0, target, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            checkGl("bind spatial shader")
            GLES31.glDispatchCompute((width + 7) / 8, (height + 7) / 8, 1)
            GLES31.glMemoryBarrier(
                GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GLES31.GL_TEXTURE_FETCH_BARRIER_BIT,
            )
            checkGl("dispatch spatial shader")
            return target
        }

        check(programs.size == 3 && textures.size == 3) { "Call prepare before dispatch" }
        val finalTarget = if (outputTex != 0) outputTex else textures[2]
        check(finalTarget != 0) { "Output texture is required when prepared without an internal output texture" }
        for (i in 0..2) {
            val stageTarget = if (i == 2) finalTarget else textures[i]
            GLES20.glUseProgram(programs[i])
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (i == 0) rgbTex else textures[i - 1])
            GLES30.glBindSampler(0, sampler)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rgbTex)
            GLES30.glBindSampler(1, sampler)
            GLES20.glUniform1i(inputLocations[i], 0)
            GLES20.glUniform1i(baseLocations[i], 1)
            GLES31.glBindImageTexture(0, stageTarget, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            checkGl("bind CuNNy stage $i")
            GLES31.glDispatchCompute((width + 7) / 8, (height + 7) / 8, 1)
            GLES31.glMemoryBarrier(
                GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GLES31.GL_TEXTURE_FETCH_BARRIER_BIT,
            )
            checkGl("dispatch CuNNy stage $i")
        }
        return finalTarget
    }

    /** 释放所有已分配的着色器程序、纹理及采样器对象。 */
    override fun close() {
        programs.forEach { if (it != 0) GLES20.glDeleteProgram(it) }
        textures.forEach { if (it != 0) GLES30.glDeleteTextures(1, intArrayOf(it), 0) }
        if (sampler != 0) GLES30.glDeleteSamplers(1, intArrayOf(sampler), 0)
        programs = IntArray(0)
        textures = IntArray(0)
        sampler = 0
        inputLocations = IntArray(0)
        baseLocations = IntArray(0)
        width = 0
        height = 0
        checkGl("close")
    }

    private fun createTexture(w: Int, h: Int): Int {
        val id = IntArray(1)
        GLES30.glGenTextures(1, id, 0)
        check(id[0] != 0) { "Could not allocate output texture" }
        try {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id[0])
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA16F, w, h)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            checkGl("allocate ${w}x$h RGBA16F texture")
            return id[0]
        } catch (e: Exception) {
            GLES30.glDeleteTextures(1, id, 0)
            throw e
        }
    }

    private fun loadProgram(path: String): Int {
        val source = assets.open(path).bufferedReader().use { it.readText() }
        val shader = GLES20.glCreateShader(GLES31.GL_COMPUTE_SHADER)
        check(shader != 0) { "Could not create compute shader: $path" }
        try {
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            checkGl("compile $path")
            check(status[0] != 0) { "Compute shader $path failed: ${GLES20.glGetShaderInfoLog(shader)}" }
            val program = GLES20.glCreateProgram()
            check(program != 0) { "Could not create program for $path" }
            GLES20.glAttachShader(program, shader)
            GLES20.glLinkProgram(program)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
            checkGl("link $path")
            if (status[0] == 0) {
                val log = GLES20.glGetProgramInfoLog(program)
                GLES20.glDeleteProgram(program)
                error("Compute program $path failed: $log")
            }
            return program
        } finally {
            GLES20.glDeleteShader(shader)
        }
    }

    private fun checkGl(stage: String) {
        val errors = mutableListOf<String>()
        var error = GLES20.glGetError()
        while (error != GLES20.GL_NO_ERROR) {
            errors += "0x${error.toString(16)}"
            error = GLES20.glGetError()
        }
        check(errors.isEmpty()) { "OpenGL error during $stage: ${errors.joinToString()}" }
    }
}
