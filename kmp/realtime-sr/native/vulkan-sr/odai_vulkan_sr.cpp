/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <jni.h>
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <limits>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "OdaiVulkanSR"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

struct VkApi {
    void* lib = nullptr;
    PFN_vkGetInstanceProcAddr getInstanceProcAddr = nullptr;
    PFN_vkCreateInstance createInstance = nullptr;
    PFN_vkEnumerateInstanceExtensionProperties enumInstExts = nullptr;
    PFN_vkDestroyInstance destroyInstance = nullptr;
    PFN_vkEnumeratePhysicalDevices enumPhysDevices = nullptr;
    PFN_vkEnumerateDeviceExtensionProperties enumDevExts = nullptr;
    PFN_vkGetPhysicalDeviceProperties getPhysProps = nullptr;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties getQueueFamilies = nullptr;
    PFN_vkGetPhysicalDeviceFormatProperties getFormatProps = nullptr;
    PFN_vkGetPhysicalDeviceMemoryProperties getMemProps = nullptr;
    PFN_vkCreateDevice createDevice = nullptr;
    PFN_vkGetDeviceProcAddr getDeviceProcAddr = nullptr;
    PFN_vkDestroyDevice destroyDevice = nullptr;
    PFN_vkGetDeviceQueue getDeviceQueue = nullptr;
    PFN_vkCreateCommandPool createCommandPool = nullptr;
    PFN_vkDestroyCommandPool destroyCommandPool = nullptr;
    PFN_vkAllocateCommandBuffers allocateCommandBuffers = nullptr;
    PFN_vkFreeCommandBuffers freeCommandBuffers = nullptr;
    PFN_vkResetCommandBuffer resetCommandBuffer = nullptr;
    PFN_vkBeginCommandBuffer beginCommandBuffer = nullptr;
    PFN_vkEndCommandBuffer endCommandBuffer = nullptr;
    PFN_vkCreateFence createFence = nullptr;
    PFN_vkDestroyFence destroyFence = nullptr;
    PFN_vkResetFences resetFences = nullptr;
    PFN_vkWaitForFences waitForFences = nullptr;
    PFN_vkCreateShaderModule createShaderModule = nullptr;
    PFN_vkDestroyShaderModule destroyShaderModule = nullptr;
    PFN_vkCreateDescriptorSetLayout createDescriptorSetLayout = nullptr;
    PFN_vkDestroyDescriptorSetLayout destroyDescriptorSetLayout = nullptr;
    PFN_vkCreatePipelineLayout createPipelineLayout = nullptr;
    PFN_vkDestroyPipelineLayout destroyPipelineLayout = nullptr;
    PFN_vkCreateComputePipelines createComputePipelines = nullptr;
    PFN_vkDestroyPipeline destroyPipeline = nullptr;
    PFN_vkCreateDescriptorPool createDescriptorPool = nullptr;
    PFN_vkDestroyDescriptorPool destroyDescriptorPool = nullptr;
    PFN_vkAllocateDescriptorSets allocateDescriptorSets = nullptr;
    PFN_vkUpdateDescriptorSets updateDescriptorSets = nullptr;
    PFN_vkCreateSampler createSampler = nullptr;
    PFN_vkDestroySampler destroySampler = nullptr;
    PFN_vkCreateImage createImage = nullptr;
    PFN_vkDestroyImage destroyImage = nullptr;
    PFN_vkAllocateMemory allocateMemory = nullptr;
    PFN_vkFreeMemory freeMemory = nullptr;
    PFN_vkBindImageMemory bindImageMemory = nullptr;
    PFN_vkCreateImageView createImageView = nullptr;
    PFN_vkDestroyImageView destroyImageView = nullptr;
    PFN_vkCmdBindPipeline cmdBindPipeline = nullptr;
    PFN_vkCmdBindDescriptorSets cmdBindDescriptorSets = nullptr;
    PFN_vkCmdPipelineBarrier cmdPipelineBarrier = nullptr;
    PFN_vkCmdDispatch cmdDispatch = nullptr;
    PFN_vkQueueSubmit queueSubmit = nullptr;
    PFN_vkDeviceWaitIdle deviceWaitIdle = nullptr;
    PFN_vkGetAndroidHardwareBufferPropertiesANDROID getAhbProps = nullptr;

    bool loadBase() {
        if (lib != nullptr) return getInstanceProcAddr != nullptr;
        lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
        if (!lib) return false;
        getInstanceProcAddr = reinterpret_cast<PFN_vkGetInstanceProcAddr>(
            dlsym(lib, "vkGetInstanceProcAddr"));
        if (!getInstanceProcAddr) return false;
        createInstance = reinterpret_cast<PFN_vkCreateInstance>(
            getInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance"));
        enumInstExts = reinterpret_cast<PFN_vkEnumerateInstanceExtensionProperties>(
            getInstanceProcAddr(VK_NULL_HANDLE, "vkEnumerateInstanceExtensionProperties"));
        return createInstance != nullptr && enumInstExts != nullptr;
    }

    bool loadInstance(VkInstance instance) {
#define LOAD_I(member, name) \
    member = reinterpret_cast<decltype(member)>(getInstanceProcAddr(instance, name)); \
    if (!member) return false
        LOAD_I(destroyInstance, "vkDestroyInstance");
        LOAD_I(enumPhysDevices, "vkEnumeratePhysicalDevices");
        LOAD_I(enumDevExts, "vkEnumerateDeviceExtensionProperties");
        LOAD_I(getPhysProps, "vkGetPhysicalDeviceProperties");
        LOAD_I(getQueueFamilies, "vkGetPhysicalDeviceQueueFamilyProperties");
        LOAD_I(getFormatProps, "vkGetPhysicalDeviceFormatProperties");
        LOAD_I(getMemProps, "vkGetPhysicalDeviceMemoryProperties");
        LOAD_I(createDevice, "vkCreateDevice");
        LOAD_I(getDeviceProcAddr, "vkGetDeviceProcAddr");
#undef LOAD_I
        return true;
    }

    bool loadDevice(VkDevice device) {
#define LOAD_D(member, name) \
    member = reinterpret_cast<decltype(member)>(getDeviceProcAddr(device, name)); \
    if (!member) return false
        LOAD_D(destroyDevice, "vkDestroyDevice");
        LOAD_D(getDeviceQueue, "vkGetDeviceQueue");
        LOAD_D(createCommandPool, "vkCreateCommandPool");
        LOAD_D(destroyCommandPool, "vkDestroyCommandPool");
        LOAD_D(allocateCommandBuffers, "vkAllocateCommandBuffers");
        LOAD_D(freeCommandBuffers, "vkFreeCommandBuffers");
        LOAD_D(resetCommandBuffer, "vkResetCommandBuffer");
        LOAD_D(beginCommandBuffer, "vkBeginCommandBuffer");
        LOAD_D(endCommandBuffer, "vkEndCommandBuffer");
        LOAD_D(createFence, "vkCreateFence");
        LOAD_D(destroyFence, "vkDestroyFence");
        LOAD_D(resetFences, "vkResetFences");
        LOAD_D(waitForFences, "vkWaitForFences");
        LOAD_D(createShaderModule, "vkCreateShaderModule");
        LOAD_D(destroyShaderModule, "vkDestroyShaderModule");
        LOAD_D(createDescriptorSetLayout, "vkCreateDescriptorSetLayout");
        LOAD_D(destroyDescriptorSetLayout, "vkDestroyDescriptorSetLayout");
        LOAD_D(createPipelineLayout, "vkCreatePipelineLayout");
        LOAD_D(destroyPipelineLayout, "vkDestroyPipelineLayout");
        LOAD_D(createComputePipelines, "vkCreateComputePipelines");
        LOAD_D(destroyPipeline, "vkDestroyPipeline");
        LOAD_D(createDescriptorPool, "vkCreateDescriptorPool");
        LOAD_D(destroyDescriptorPool, "vkDestroyDescriptorPool");
        LOAD_D(allocateDescriptorSets, "vkAllocateDescriptorSets");
        LOAD_D(updateDescriptorSets, "vkUpdateDescriptorSets");
        LOAD_D(createSampler, "vkCreateSampler");
        LOAD_D(destroySampler, "vkDestroySampler");
        LOAD_D(createImage, "vkCreateImage");
        LOAD_D(destroyImage, "vkDestroyImage");
        LOAD_D(allocateMemory, "vkAllocateMemory");
        LOAD_D(freeMemory, "vkFreeMemory");
        LOAD_D(bindImageMemory, "vkBindImageMemory");
        LOAD_D(createImageView, "vkCreateImageView");
        LOAD_D(destroyImageView, "vkDestroyImageView");
        LOAD_D(cmdBindPipeline, "vkCmdBindPipeline");
        LOAD_D(cmdBindDescriptorSets, "vkCmdBindDescriptorSets");
        LOAD_D(cmdPipelineBarrier, "vkCmdPipelineBarrier");
        LOAD_D(cmdDispatch, "vkCmdDispatch");
        LOAD_D(queueSubmit, "vkQueueSubmit");
        LOAD_D(deviceWaitIdle, "vkDeviceWaitIdle");
        LOAD_D(getAhbProps, "vkGetAndroidHardwareBufferPropertiesANDROID");
#undef LOAD_D
        return true;
    }
};

struct EglApi {
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC getNativeClientBuffer = nullptr;
    PFNEGLCREATEIMAGEKHRPROC createImage = nullptr;
    PFNEGLDESTROYIMAGEKHRPROC destroyImage = nullptr;
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC imageTargetTexture2D = nullptr;
    bool attempted = false;
    bool loaded = false;

    bool ensureLoaded() {
        if (attempted) return loaded;
        attempted = true;
        getNativeClientBuffer = reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(
            eglGetProcAddress("eglGetNativeClientBufferANDROID"));
        createImage = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(
            eglGetProcAddress("eglCreateImageKHR"));
        destroyImage = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(
            eglGetProcAddress("eglDestroyImageKHR"));
        imageTargetTexture2D = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(
            eglGetProcAddress("glEGLImageTargetTexture2DOES"));
        loaded = getNativeClientBuffer && createImage && destroyImage && imageTargetTexture2D;
        return loaded;
    }
};

std::mutex g_apiMutex;
VkApi g_probeApi;
EglApi g_eglApi;

bool hasExtension(const std::vector<VkExtensionProperties>& exts, const char* name) {
    for (const auto& e : exts) {
        if (std::strcmp(e.extensionName, name) == 0) return true;
    }
    return false;
}

std::vector<const char*> requiredDeviceExtensions() {
    return {
        VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME,
        VK_KHR_GET_MEMORY_REQUIREMENTS_2_EXTENSION_NAME,
        VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME,
        VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME,
    };
}

bool pickPhysicalDevice(
    const VkApi& api,
    VkInstance instance,
    VkPhysicalDevice* outPhys,
    uint32_t* outQueueFamily,
    std::string* outError
) {
    uint32_t count = 0;
    if (api.enumPhysDevices(instance, &count, nullptr) != VK_SUCCESS || count == 0) {
        if (outError) *outError = "No Vulkan physical devices";
        return false;
    }
    std::vector<VkPhysicalDevice> devices(count);
    if (api.enumPhysDevices(instance, &count, devices.data()) != VK_SUCCESS) {
        if (outError) *outError = "vkEnumeratePhysicalDevices failed";
        return false;
    }
    const auto reqExts = requiredDeviceExtensions();
    for (VkPhysicalDevice dev : devices) {
        VkPhysicalDeviceProperties props{};
        api.getPhysProps(dev, &props);
        if (VK_VERSION_MAJOR(props.apiVersion) < 1 ||
            (VK_VERSION_MAJOR(props.apiVersion) == 1 && VK_VERSION_MINOR(props.apiVersion) < 1)) {
            continue;
        }
        uint32_t extCount = 0;
        if (api.enumDevExts(dev, nullptr, &extCount, nullptr) != VK_SUCCESS) continue;
        std::vector<VkExtensionProperties> exts(extCount);
        if (api.enumDevExts(dev, nullptr, &extCount, exts.data()) != VK_SUCCESS) continue;
        bool allExts = true;
        for (const char* name : reqExts) {
            if (!hasExtension(exts, name)) {
                allExts = false;
                break;
            }
        }
        if (!allExts) continue;

        VkFormatProperties fmtProps{};
        api.getFormatProps(dev, VK_FORMAT_R8G8B8A8_UNORM, &fmtProps);
        const VkFormatFeatureFlags needed =
            VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT |
            VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT |
            VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT;
        if ((fmtProps.optimalTilingFeatures & needed) != needed) continue;

        uint32_t qCount = 0;
        api.getQueueFamilies(dev, &qCount, nullptr);
        std::vector<VkQueueFamilyProperties> queues(qCount);
        api.getQueueFamilies(dev, &qCount, queues.data());
        for (uint32_t i = 0; i < qCount; ++i) {
            if (queues[i].queueFlags & VK_QUEUE_COMPUTE_BIT) {
                if (outPhys) *outPhys = dev;
                if (outQueueFamily) *outQueueFamily = i;
                return true;
            }
        }
    }
    if (outError) *outError = "No Vulkan 1.1+ compute device with AHardwareBuffer RGBA8 image support";
    return false;
}

bool createVkInstance(const VkApi& api, VkInstance* outInstance, std::string* outError) {
    uint32_t instExtCount = 0;
    if (api.enumInstExts(nullptr, &instExtCount, nullptr) != VK_SUCCESS) {
        if (outError) *outError = "vkEnumerateInstanceExtensionProperties failed";
        return false;
    }
    std::vector<VkExtensionProperties> instExts(instExtCount);
    if (api.enumInstExts(nullptr, &instExtCount, instExts.data()) != VK_SUCCESS) {
        if (outError) *outError = "vkEnumerateInstanceExtensionProperties read failed";
        return false;
    }
    std::vector<const char*> enabled;
    if (hasExtension(instExts, VK_KHR_EXTERNAL_MEMORY_CAPABILITIES_EXTENSION_NAME)) {
        enabled.push_back(VK_KHR_EXTERNAL_MEMORY_CAPABILITIES_EXTENSION_NAME);
    }
    if (hasExtension(instExts, VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME)) {
        enabled.push_back(VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME);
    }

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "OnDeviceAI-VulkanSR";
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo ci{};
    ci.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ci.pApplicationInfo = &appInfo;
    ci.enabledExtensionCount = static_cast<uint32_t>(enabled.size());
    ci.ppEnabledExtensionNames = enabled.empty() ? nullptr : enabled.data();
    VkResult res = api.createInstance(&ci, nullptr, outInstance);
    if (res != VK_SUCCESS) {
        if (outError) *outError = "vkCreateInstance failed: " + std::to_string(res);
        return false;
    }
    return true;
}

uint32_t findMemoryType(uint32_t typeBits, const VkPhysicalDeviceMemoryProperties& memProps) {
    for (uint32_t i = 0; i < memProps.memoryTypeCount; ++i) {
        if ((typeBits & (1u << i)) != 0u &&
            (memProps.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0u) {
            return i;
        }
    }
    for (uint32_t i = 0; i < memProps.memoryTypeCount; ++i) {
        if ((typeBits & (1u << i)) != 0u) return i;
    }
    return std::numeric_limits<uint32_t>::max();
}

struct ImportedImage {
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkImageView view = VK_NULL_HANDLE;
};

struct VulkanEngine {
    VkApi api;
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physicalDevice = VK_NULL_HANDLE;
    VkPhysicalDeviceMemoryProperties memProps{};
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t queueFamily = 0;
    VkCommandPool commandPool = VK_NULL_HANDLE;
    VkCommandBuffer commandBuffer = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;
    VkDescriptorSetLayout setLayout = VK_NULL_HANDLE;
    VkPipelineLayout pipelineLayout = VK_NULL_HANDLE;
    VkShaderModule shaderModule = VK_NULL_HANDLE;
    VkPipeline pipeline = VK_NULL_HANDLE;
    VkDescriptorPool descriptorPool = VK_NULL_HANDLE;
    VkDescriptorSet descriptorSet = VK_NULL_HANDLE;
    VkSampler sampler = VK_NULL_HANDLE;
    std::string lastError;

    ~VulkanEngine() {
        if (device != VK_NULL_HANDLE && api.deviceWaitIdle) {
            api.deviceWaitIdle(device);
        }
        if (sampler != VK_NULL_HANDLE && api.destroySampler) api.destroySampler(device, sampler, nullptr);
        if (descriptorPool != VK_NULL_HANDLE && api.destroyDescriptorPool) api.destroyDescriptorPool(device, descriptorPool, nullptr);
        if (pipeline != VK_NULL_HANDLE && api.destroyPipeline) api.destroyPipeline(device, pipeline, nullptr);
        if (shaderModule != VK_NULL_HANDLE && api.destroyShaderModule) api.destroyShaderModule(device, shaderModule, nullptr);
        if (pipelineLayout != VK_NULL_HANDLE && api.destroyPipelineLayout) api.destroyPipelineLayout(device, pipelineLayout, nullptr);
        if (setLayout != VK_NULL_HANDLE && api.destroyDescriptorSetLayout) api.destroyDescriptorSetLayout(device, setLayout, nullptr);
        if (fence != VK_NULL_HANDLE && api.destroyFence) api.destroyFence(device, fence, nullptr);
        if (commandBuffer != VK_NULL_HANDLE && api.freeCommandBuffers) {
            api.freeCommandBuffers(device, commandPool, 1, &commandBuffer);
        }
        if (commandPool != VK_NULL_HANDLE && api.destroyCommandPool) api.destroyCommandPool(device, commandPool, nullptr);
        if (device != VK_NULL_HANDLE && api.destroyDevice) api.destroyDevice(device, nullptr);
        if (instance != VK_NULL_HANDLE && api.destroyInstance) api.destroyInstance(instance, nullptr);
    }

    void destroyImported(ImportedImage& img) {
        if (img.view != VK_NULL_HANDLE) {
            api.destroyImageView(device, img.view, nullptr);
            img.view = VK_NULL_HANDLE;
        }
        if (img.image != VK_NULL_HANDLE && api.destroyImage) {
            api.destroyImage(device, img.image, nullptr);
            img.image = VK_NULL_HANDLE;
        }
        if (img.memory != VK_NULL_HANDLE) {
            api.freeMemory(device, img.memory, nullptr);
            img.memory = VK_NULL_HANDLE;
        }
    }

    bool importAhb(
        AHardwareBuffer* ahb,
        VkImageUsageFlags usage,
        ImportedImage* out,
        uint32_t* outWidth,
        uint32_t* outHeight
    ) {
        AHardwareBuffer_Desc desc{};
        AHardwareBuffer_describe(ahb, &desc);
        if (desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM) {
            lastError = "AHardwareBuffer must be R8G8B8A8_UNORM";
            return false;
        }
        if (desc.width == 0 || desc.height == 0) {
            lastError = "AHardwareBuffer has zero dimension";
            return false;
        }

        VkAndroidHardwareBufferPropertiesANDROID ahbProps{};
        ahbProps.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
        VkResult res = api.getAhbProps(device, ahb, &ahbProps);
        if (res != VK_SUCCESS) {
            lastError = "vkGetAndroidHardwareBufferPropertiesANDROID failed: " + std::to_string(res);
            return false;
        }

        VkExternalMemoryImageCreateInfo extInfo{};
        extInfo.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
        extInfo.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;

        VkImageCreateInfo imgInfo{};
        imgInfo.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        imgInfo.pNext = &extInfo;
        imgInfo.imageType = VK_IMAGE_TYPE_2D;
        imgInfo.format = VK_FORMAT_R8G8B8A8_UNORM;
        imgInfo.extent = {desc.width, desc.height, 1};
        imgInfo.mipLevels = 1;
        imgInfo.arrayLayers = 1;
        imgInfo.samples = VK_SAMPLE_COUNT_1_BIT;
        imgInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
        imgInfo.usage = usage;
        imgInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        imgInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

        res = api.createImage(device, &imgInfo, nullptr, &out->image);
        if (res != VK_SUCCESS) {
            lastError = "vkCreateImage failed: " + std::to_string(res);
            return false;
        }

        const uint32_t memType = findMemoryType(ahbProps.memoryTypeBits, memProps);
        if (memType == std::numeric_limits<uint32_t>::max()) {
            lastError = "No compatible Vulkan memory type for AHardwareBuffer";
            destroyImported(*out);
            return false;
        }

        VkImportAndroidHardwareBufferInfoANDROID importInfo{};
        importInfo.sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID;
        importInfo.buffer = ahb;

        VkMemoryDedicatedAllocateInfo dedicated{};
        dedicated.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
        dedicated.pNext = &importInfo;
        dedicated.image = out->image;

        VkMemoryAllocateInfo allocInfo{};
        allocInfo.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        allocInfo.pNext = &dedicated;
        allocInfo.allocationSize = ahbProps.allocationSize;
        allocInfo.memoryTypeIndex = memType;

        res = api.allocateMemory(device, &allocInfo, nullptr, &out->memory);
        if (res != VK_SUCCESS) {
            lastError = "vkAllocateMemory(AHB import) failed: " + std::to_string(res);
            destroyImported(*out);
            return false;
        }

        res = api.bindImageMemory(device, out->image, out->memory, 0);
        if (res != VK_SUCCESS) {
            lastError = "vkBindImageMemory failed: " + std::to_string(res);
            destroyImported(*out);
            return false;
        }

        VkImageViewCreateInfo viewInfo{};
        viewInfo.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        viewInfo.image = out->image;
        viewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D;
        viewInfo.format = VK_FORMAT_R8G8B8A8_UNORM;
        viewInfo.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

        res = api.createImageView(device, &viewInfo, nullptr, &out->view);
        if (res != VK_SUCCESS) {
            lastError = "vkCreateImageView failed: " + std::to_string(res);
            destroyImported(*out);
            return false;
        }

        if (outWidth) *outWidth = desc.width;
        if (outHeight) *outHeight = desc.height;
        return true;
    }

    bool init(const uint8_t* spvData, size_t spvSize) {
        if (!api.loadBase()) {
            lastError = "libvulkan.so unavailable";
            return false;
        }
        if (!createVkInstance(api, &instance, &lastError)) return false;
        if (!api.loadInstance(instance)) {
            lastError = "Failed to load Vulkan instance functions";
            return false;
        }
        if (!pickPhysicalDevice(api, instance, &physicalDevice, &queueFamily, &lastError)) {
            return false;
        }
        api.getMemProps(physicalDevice, &memProps);

        float priority = 1.0f;
        VkDeviceQueueCreateInfo qci{};
        qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        qci.queueFamilyIndex = queueFamily;
        qci.queueCount = 1;
        qci.pQueuePriorities = &priority;

        const auto devExts = requiredDeviceExtensions();
        VkDeviceCreateInfo dci{};
        dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        dci.queueCreateInfoCount = 1;
        dci.pQueueCreateInfos = &qci;
        dci.enabledExtensionCount = static_cast<uint32_t>(devExts.size());
        dci.ppEnabledExtensionNames = devExts.data();

        VkResult res = api.createDevice(physicalDevice, &dci, nullptr, &device);
        if (res != VK_SUCCESS) {
            lastError = "vkCreateDevice failed: " + std::to_string(res);
            return false;
        }
        if (!api.loadDevice(device)) {
            lastError = "Failed to load Vulkan device functions";
            return false;
        }
        api.getDeviceQueue(device, queueFamily, 0, &queue);

        VkCommandPoolCreateInfo poolInfo{};
        poolInfo.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        poolInfo.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        poolInfo.queueFamilyIndex = queueFamily;
        res = api.createCommandPool(device, &poolInfo, nullptr, &commandPool);
        if (res != VK_SUCCESS) {
            lastError = "vkCreateCommandPool failed: " + std::to_string(res);
            return false;
        }

        VkCommandBufferAllocateInfo cbInfo{};
        cbInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        cbInfo.commandPool = commandPool;
        cbInfo.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        cbInfo.commandBufferCount = 1;
        res = api.allocateCommandBuffers(device, &cbInfo, &commandBuffer);
        if (res != VK_SUCCESS) {
            lastError = "vkAllocateCommandBuffers failed: " + std::to_string(res);
            return false;
        }

        VkFenceCreateInfo fenceInfo{};
        fenceInfo.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        res = api.createFence(device, &fenceInfo, nullptr, &fence);
        if (res != VK_SUCCESS) {
            lastError = "vkCreateFence failed: " + std::to_string(res);
            return false;
        }

        VkSamplerCreateInfo sampInfo{};
        sampInfo.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
        sampInfo.magFilter = VK_FILTER_LINEAR;
        sampInfo.minFilter = VK_FILTER_LINEAR;
        sampInfo.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sampInfo.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        sampInfo.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        res = api.createSampler(device, &sampInfo, nullptr, &sampler);
        if (res != VK_SUCCESS) {
            lastError = "vkCreateSampler failed: " + std::to_string(res);
            return false;
        }

        VkDescriptorSetLayoutBinding bindings[2]{};
        bindings[0].binding = 0;
        bindings[0].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        bindings[0].descriptorCount = 1;
        bindings[0].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
        bindings[1].binding = 1;
        bindings[1].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
        bindings[1].descriptorCount = 1;
        bindings[1].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;

        VkDescriptorSetLayoutCreateInfo dslInfo{};
        dslInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
        dslInfo.bindingCount = 2;
        dslInfo.pBindings = bindings;
        res = api.createDescriptorSetLayout(device, &dslInfo, nullptr, &setLayout);
        if (res != VK_SUCCESS) {
            lastError = "vkCreateDescriptorSetLayout failed: " + std::to_string(res);
            return false;
        }

        VkPipelineLayoutCreateInfo plInfo{};
        plInfo.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        plInfo.setLayoutCount = 1;
        plInfo.pSetLayouts = &setLayout;
        res = api.createPipelineLayout(device, &plInfo, nullptr, &pipelineLayout);
        if (res != VK_SUCCESS) {
            lastError = "vkCreatePipelineLayout failed: " + std::to_string(res);
            return false;
        }

        if (spvSize == 0 || (spvSize % 4) != 0) {
            lastError = "Invalid SPIR-V byte size";
            return false;
        }
        VkShaderModuleCreateInfo smInfo{};
        smInfo.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        smInfo.codeSize = spvSize;
        smInfo.pCode = reinterpret_cast<const uint32_t*>(spvData);
        res = api.createShaderModule(device, &smInfo, nullptr, &shaderModule);
        if (res != VK_SUCCESS) {
            lastError = "vkCreateShaderModule failed: " + std::to_string(res);
            return false;
        }

        VkComputePipelineCreateInfo cpInfo{};
        cpInfo.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
        cpInfo.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        cpInfo.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        cpInfo.stage.module = shaderModule;
        cpInfo.stage.pName = "main";
        cpInfo.layout = pipelineLayout;
        res = api.createComputePipelines(device, VK_NULL_HANDLE, 1, &cpInfo, nullptr, &pipeline);
        if (res != VK_SUCCESS) {
            lastError = "vkCreateComputePipelines failed: " + std::to_string(res);
            return false;
        }

        VkDescriptorPoolSize poolSizes[2]{};
        poolSizes[0].type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        poolSizes[0].descriptorCount = 1;
        poolSizes[1].type = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
        poolSizes[1].descriptorCount = 1;
        VkDescriptorPoolCreateInfo dpInfo{};
        dpInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
        dpInfo.maxSets = 1;
        dpInfo.poolSizeCount = 2;
        dpInfo.pPoolSizes = poolSizes;
        res = api.createDescriptorPool(device, &dpInfo, nullptr, &descriptorPool);
        if (res != VK_SUCCESS) {
            lastError = "vkCreateDescriptorPool failed: " + std::to_string(res);
            return false;
        }

        VkDescriptorSetAllocateInfo dsInfo{};
        dsInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        dsInfo.descriptorPool = descriptorPool;
        dsInfo.descriptorSetCount = 1;
        dsInfo.pSetLayouts = &setLayout;
        res = api.allocateDescriptorSets(device, &dsInfo, &descriptorSet);
        if (res != VK_SUCCESS) {
            lastError = "vkAllocateDescriptorSets failed: " + std::to_string(res);
            return false;
        }
        return true;
    }

    bool process(AHardwareBuffer* inputAhb, AHardwareBuffer* outputAhb) {
        ImportedImage inputImg{};
        ImportedImage outputImg{};
        uint32_t inW = 0, inH = 0, outW = 0, outH = 0;
        if (!importAhb(inputAhb, VK_IMAGE_USAGE_SAMPLED_BIT, &inputImg, &inW, &inH)) {
            return false;
        }
        if (!importAhb(outputAhb, VK_IMAGE_USAGE_STORAGE_BIT, &outputImg, &outW, &outH)) {
            destroyImported(inputImg);
            return false;
        }
        if (outW != inW * 2 || outH != inH * 2) {
            lastError = "Output AHardwareBuffer must be exactly 2x input dimensions";
            destroyImported(outputImg);
            destroyImported(inputImg);
            return false;
        }

        VkDescriptorImageInfo inDesc{};
        inDesc.sampler = sampler;
        inDesc.imageView = inputImg.view;
        inDesc.imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

        VkDescriptorImageInfo outDesc{};
        outDesc.imageView = outputImg.view;
        outDesc.imageLayout = VK_IMAGE_LAYOUT_GENERAL;

        VkWriteDescriptorSet writes[2]{};
        writes[0].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[0].dstSet = descriptorSet;
        writes[0].dstBinding = 0;
        writes[0].descriptorCount = 1;
        writes[0].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        writes[0].pImageInfo = &inDesc;

        writes[1].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[1].dstSet = descriptorSet;
        writes[1].dstBinding = 1;
        writes[1].descriptorCount = 1;
        writes[1].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
        writes[1].pImageInfo = &outDesc;
        api.updateDescriptorSets(device, 2, writes, 0, nullptr);

        api.resetFences(device, 1, &fence);
        api.resetCommandBuffer(commandBuffer, 0);

        VkCommandBufferBeginInfo beginInfo{};
        beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        beginInfo.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        VkResult res = api.beginCommandBuffer(commandBuffer, &beginInfo);
        if (res != VK_SUCCESS) {
            lastError = "vkBeginCommandBuffer failed: " + std::to_string(res);
            destroyImported(outputImg);
            destroyImported(inputImg);
            return false;
        }

        VkImageMemoryBarrier preBarriers[2]{};
        preBarriers[0].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        preBarriers[0].srcAccessMask = 0;
        preBarriers[0].dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
        preBarriers[0].oldLayout = VK_IMAGE_LAYOUT_GENERAL;
        preBarriers[0].newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        preBarriers[0].srcQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL;
        preBarriers[0].dstQueueFamilyIndex = queueFamily;
        preBarriers[0].image = inputImg.image;
        preBarriers[0].subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

        preBarriers[1].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        preBarriers[1].srcAccessMask = 0;
        preBarriers[1].dstAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        preBarriers[1].oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        preBarriers[1].newLayout = VK_IMAGE_LAYOUT_GENERAL;
        preBarriers[1].srcQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL;
        preBarriers[1].dstQueueFamilyIndex = queueFamily;
        preBarriers[1].image = outputImg.image;
        preBarriers[1].subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

        api.cmdPipelineBarrier(
            commandBuffer,
            VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            0, 0, nullptr, 0, nullptr, 2, preBarriers);

        api.cmdBindPipeline(commandBuffer, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
        api.cmdBindDescriptorSets(
            commandBuffer, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, 1, &descriptorSet, 0, nullptr);
        api.cmdDispatch(commandBuffer, (inW + 7u) / 8u, (inH + 7u) / 8u, 1u);

        VkImageMemoryBarrier postBarrier{};
        postBarrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        postBarrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        postBarrier.dstAccessMask = 0;
        postBarrier.oldLayout = VK_IMAGE_LAYOUT_GENERAL;
        postBarrier.newLayout = VK_IMAGE_LAYOUT_GENERAL;
        postBarrier.srcQueueFamilyIndex = queueFamily;
        postBarrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL;
        postBarrier.image = outputImg.image;
        postBarrier.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

        api.cmdPipelineBarrier(
            commandBuffer,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
            0, 0, nullptr, 0, nullptr, 1, &postBarrier);

        res = api.endCommandBuffer(commandBuffer);
        if (res != VK_SUCCESS) {
            lastError = "vkEndCommandBuffer failed: " + std::to_string(res);
            destroyImported(outputImg);
            destroyImported(inputImg);
            return false;
        }

        VkSubmitInfo submitInfo{};
        submitInfo.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        submitInfo.commandBufferCount = 1;
        submitInfo.pCommandBuffers = &commandBuffer;
        res = api.queueSubmit(queue, 1, &submitInfo, fence);
        if (res != VK_SUCCESS) {
            lastError = "vkQueueSubmit failed: " + std::to_string(res);
            destroyImported(outputImg);
            destroyImported(inputImg);
            return false;
        }

        constexpr uint64_t kFenceTimeoutNs = 5'000'000'000ULL;
        res = api.waitForFences(device, 1, &fence, VK_TRUE, kFenceTimeoutNs);
        if (res != VK_SUCCESS) {
            lastError = "vkWaitForFences failed: " + std::to_string(res);
            api.deviceWaitIdle(device);
            destroyImported(outputImg);
            destroyImported(inputImg);
            return false;
        }

        destroyImported(outputImg);
        destroyImported(inputImg);
        return true;
    }
};

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_io_ondeviceai_kmp_realtimesr_VulkanSrNative_nativeIsSupported(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_apiMutex);
    if (!g_probeApi.loadBase()) return JNI_FALSE;
    VkInstance instance = VK_NULL_HANDLE;
    std::string err;
    if (!createVkInstance(g_probeApi, &instance, &err)) {
        LOGW("Vulkan probe instance failed: %s", err.c_str());
        return JNI_FALSE;
    }
    bool ok = g_probeApi.loadInstance(instance) &&
              pickPhysicalDevice(g_probeApi, instance, nullptr, nullptr, &err);
    if (!ok) {
        LOGW("Vulkan probe device failed: %s", err.c_str());
    }
    if (g_probeApi.destroyInstance) {
        g_probeApi.destroyInstance(instance, nullptr);
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_io_ondeviceai_kmp_realtimesr_VulkanSrNative_nativeCreateEngine(
    JNIEnv* env, jclass, jbyteArray spvArray
) {
    if (!spvArray) return 0;
    const jsize len = env->GetArrayLength(spvArray);
    if (len <= 0) return 0;
    std::vector<uint8_t> spv(static_cast<size_t>(len));
    env->GetByteArrayRegion(spvArray, 0, len, reinterpret_cast<jbyte*>(spv.data()));
    auto* engine = new VulkanEngine();
    if (!engine->init(spv.data(), spv.size())) {
        LOGW("VulkanEngine init failed: %s", engine->lastError.c_str());
        delete engine;
        return 0;
    }
    return reinterpret_cast<jlong>(engine);
}

JNIEXPORT jboolean JNICALL
Java_io_ondeviceai_kmp_realtimesr_VulkanSrNative_nativeProcess(
    JNIEnv* env, jclass, jlong handle, jobject inputObj, jobject outputObj
) {
    if (handle == 0 || !inputObj || !outputObj) return JNI_FALSE;
    auto* engine = reinterpret_cast<VulkanEngine*>(handle);
    AHardwareBuffer* inAhb = AHardwareBuffer_fromHardwareBuffer(env, inputObj);
    AHardwareBuffer* outAhb = AHardwareBuffer_fromHardwareBuffer(env, outputObj);
    if (!inAhb || !outAhb) {
        engine->lastError = "AHardwareBuffer_fromHardwareBuffer returned null";
        return JNI_FALSE;
    }
    return engine->process(inAhb, outAhb) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_io_ondeviceai_kmp_realtimesr_VulkanSrNative_nativeLastError(
    JNIEnv* env, jclass, jlong handle
) {
    if (handle == 0) return env->NewStringUTF("null engine handle");
    auto* engine = reinterpret_cast<VulkanEngine*>(handle);
    return env->NewStringUTF(engine->lastError.c_str());
}

JNIEXPORT void JNICALL
Java_io_ondeviceai_kmp_realtimesr_VulkanSrNative_nativeDestroyEngine(
    JNIEnv*, jclass, jlong handle
) {
    if (handle == 0) return;
    delete reinterpret_cast<VulkanEngine*>(handle);
}

JNIEXPORT jlong JNICALL
Java_io_ondeviceai_kmp_realtimesr_VulkanSrNative_nativeImportHardwareBufferToTexture(
    JNIEnv* env, jclass, jint textureId, jobject bufferObj
) {
    if (textureId <= 0 || !bufferObj) return 0;
    std::lock_guard<std::mutex> lock(g_apiMutex);
    if (!g_eglApi.ensureLoaded()) {
        LOGW("EGLImage Android extensions unavailable");
        return 0;
    }
    EGLDisplay display = eglGetCurrentDisplay();
    if (display == EGL_NO_DISPLAY) {
        LOGW("No current EGLDisplay");
        return 0;
    }
    AHardwareBuffer* ahb = AHardwareBuffer_fromHardwareBuffer(env, bufferObj);
    if (!ahb) return 0;
    EGLClientBuffer clientBuf = g_eglApi.getNativeClientBuffer(ahb);
    if (!clientBuf) return 0;
    const EGLint attribs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    EGLImageKHR image = g_eglApi.createImage(
        display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, clientBuf, attribs);
    if (image == EGL_NO_IMAGE_KHR) {
        LOGW("eglCreateImageKHR(AHB) failed: 0x%x", eglGetError());
        return 0;
    }
    glBindTexture(GL_TEXTURE_2D, static_cast<GLuint>(textureId));
    g_eglApi.imageTargetTexture2D(GL_TEXTURE_2D, static_cast<GLeglImageOES>(image));
    return reinterpret_cast<jlong>(image);
}

JNIEXPORT void JNICALL
Java_io_ondeviceai_kmp_realtimesr_VulkanSrNative_nativeDestroyEglImage(
    JNIEnv*, jclass, jlong imageHandle
) {
    if (imageHandle == 0) return;
    std::lock_guard<std::mutex> lock(g_apiMutex);
    if (!g_eglApi.ensureLoaded()) return;
    EGLDisplay display = eglGetCurrentDisplay();
    if (display == EGL_NO_DISPLAY) return;
    g_eglApi.destroyImage(display, reinterpret_cast<EGLImageKHR>(imageHandle));
}

} // extern "C"
