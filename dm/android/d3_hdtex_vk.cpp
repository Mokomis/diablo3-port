// Standalone Vulkan 1.1 compute backend for 2x SRVGGNetCompact texture upscaling, mipmap generation,
// and BC1/BC2/BC3 encoding. Resolves libvulkan.so dynamically via dlsym so it stays independent of vk_driver.c.
#include "d3_hdtex_vk.h"

#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vector>

#include "hdtex_shaders/bc_decode_spv.h"
#include "hdtex_shaders/bc_encode_spv.h"
#include "hdtex_shaders/mip_down_spv.h"
#include "hdtex_shaders/sr_fast_spv.h"
#include "hdtex_shaders/sr_first_spv.h"
#include "hdtex_shaders/sr_last_spv.h"
#include "hdtex_shaders/sr_mid_spv.h"
#include "hdtex_shaders/sr_norm_spv.h"

namespace {

static constexpr uint32_t MAX_IN_DIM = 512;
static constexpr uint32_t MAX_OUT_DIM = 1024;
static constexpr VkDeviceSize IMG_BUF_BYTES = VkDeviceSize(MAX_OUT_DIM) * MAX_OUT_DIM * 8ull;  // RGBA16F
static constexpr VkDeviceSize BC_IN_BYTES = 262144ull;                                         // 512x512 BC3 = 256 KB
static constexpr VkDeviceSize BC_OUT_BYTES = 1048576ull;                                       // 1024x1024 BC3 = 1 MB
static constexpr VkDeviceSize STAGE_OUT_BYTES = 2097152ull;                                    // full mip chain <= 1.4 MB

struct SrHeader {
    uint32_t magic;
    uint32_t version;
    uint32_t num_feat;
    uint32_t num_conv;
    uint32_t upscale;
    uint32_t reserved[3];
};

struct Buf {
    VkBuffer buf = VK_NULL_HANDLE;
    VkDeviceMemory mem = VK_NULL_HANDLE;
    VkDeviceSize size = 0;
    void *mapped = nullptr;
};

struct Pipe {
    VkDescriptorSetLayout dsl = VK_NULL_HANDLE;
    VkPipelineLayout pl = VK_NULL_HANDLE;
    VkPipeline pipe = VK_NULL_HANDLE;
    VkShaderModule mod = VK_NULL_HANDLE;
};

struct VkApi {
    void *lib = nullptr;
    PFN_vkGetInstanceProcAddr gipa = nullptr;
    PFN_vkGetDeviceProcAddr gdpa = nullptr;
    PFN_vkCreateInstance createInstance = nullptr;
    PFN_vkDestroyInstance destroyInstance = nullptr;
    PFN_vkEnumeratePhysicalDevices enumPhysical = nullptr;
    PFN_vkGetPhysicalDeviceProperties getProps = nullptr;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties getQueueProps = nullptr;
    PFN_vkGetPhysicalDeviceMemoryProperties getMemProps = nullptr;
    PFN_vkCreateDevice createDevice = nullptr;

    PFN_vkDestroyDevice destroyDevice = nullptr;
    PFN_vkGetDeviceQueue getQueue = nullptr;
    PFN_vkCreateCommandPool createCmdPool = nullptr;
    PFN_vkDestroyCommandPool destroyCmdPool = nullptr;
    PFN_vkAllocateCommandBuffers allocCmds = nullptr;
    PFN_vkBeginCommandBuffer beginCmd = nullptr;
    PFN_vkEndCommandBuffer endCmd = nullptr;
    PFN_vkResetCommandPool resetCmdPool = nullptr;
    PFN_vkQueueSubmit queueSubmit = nullptr;
    PFN_vkCreateFence createFence = nullptr;
    PFN_vkDestroyFence destroyFence = nullptr;
    PFN_vkWaitForFences waitFences = nullptr;
    PFN_vkResetFences resetFences = nullptr;
    PFN_vkCreateBuffer createBuffer = nullptr;
    PFN_vkDestroyBuffer destroyBuffer = nullptr;
    PFN_vkGetBufferMemoryRequirements getBufMemReq = nullptr;
    PFN_vkAllocateMemory allocMem = nullptr;
    PFN_vkFreeMemory freeMem = nullptr;
    PFN_vkBindBufferMemory bindBufMem = nullptr;
    PFN_vkMapMemory mapMem = nullptr;
    PFN_vkUnmapMemory unmapMem = nullptr;
    PFN_vkCreateShaderModule createShader = nullptr;
    PFN_vkDestroyShaderModule destroyShader = nullptr;
    PFN_vkCreateDescriptorSetLayout createDsl = nullptr;
    PFN_vkDestroyDescriptorSetLayout destroyDsl = nullptr;
    PFN_vkCreateDescriptorPool createDescPool = nullptr;
    PFN_vkDestroyDescriptorPool destroyDescPool = nullptr;
    PFN_vkAllocateDescriptorSets allocDescSets = nullptr;
    PFN_vkUpdateDescriptorSets updateDescSets = nullptr;
    PFN_vkCreatePipelineLayout createPipeLayout = nullptr;
    PFN_vkDestroyPipelineLayout destroyPipeLayout = nullptr;
    PFN_vkCreateComputePipelines createComputePipes = nullptr;
    PFN_vkDestroyPipeline destroyPipe = nullptr;
    PFN_vkCmdBindPipeline cmdBindPipe = nullptr;
    PFN_vkCmdBindDescriptorSets cmdBindDesc = nullptr;
    PFN_vkCmdPushConstants cmdPushConst = nullptr;
    PFN_vkCmdDispatch cmdDispatch = nullptr;
    PFN_vkCmdCopyBuffer cmdCopyBuf = nullptr;
    PFN_vkCmdPipelineBarrier cmdBarrier = nullptr;
    PFN_vkDeviceWaitIdle deviceWaitIdle = nullptr;
};

}  // namespace

struct d3_hdtex_vk {
    VkApi vk{};
    VkInstance inst = VK_NULL_HANDLE;
    VkPhysicalDevice phys = VK_NULL_HANDLE;
    VkDevice dev = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t qfam = 0;
    VkPhysicalDeviceMemoryProperties mem_props{};

    VkCommandPool cmd_pool = VK_NULL_HANDLE;
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;
    VkDescriptorPool desc_pool = VK_NULL_HANDLE;

    uint32_t num_feat = 64;
    uint32_t num_conv = 16;
    uint32_t w0_u32 = 0, b0_u32 = 0, p0_u32 = 0;
    uint32_t mid_stride_u32 = 0, mid_b_off_u32 = 0, mid_p_off_u32 = 0;
    uint32_t wl_u32 = 0, bl_u32 = 0;

    Buf weights{};
    Buf stage_in{};
    Buf stage_out{};
    Buf bc_in{};
    Buf bc_out{};
    Buf img_a{};
    Buf img_b{};
    Buf feat_a{};
    Buf feat_b{};

    Pipe p_bc_dec{};
    Pipe p_sr_fast{};
    Pipe p_sr_norm{};
    Pipe p_sr_first{};
    Pipe p_sr_mid{};
    Pipe p_sr_last{};
    Pipe p_mip{};
    Pipe p_bc_enc{};

    VkDescriptorSet ds_dec = VK_NULL_HANDLE;
    VkDescriptorSet ds_fast = VK_NULL_HANDLE;
    VkDescriptorSet ds_norm = VK_NULL_HANDLE;
    VkDescriptorSet ds_first = VK_NULL_HANDLE;
    VkDescriptorSet ds_mid_ab = VK_NULL_HANDLE;
    VkDescriptorSet ds_mid_ba = VK_NULL_HANDLE;
    VkDescriptorSet ds_last_a = VK_NULL_HANDLE;
    VkDescriptorSet ds_last_b = VK_NULL_HANDLE;
    VkDescriptorSet ds_mip_ba = VK_NULL_HANDLE;
    VkDescriptorSet ds_mip_ab = VK_NULL_HANDLE;
    VkDescriptorSet ds_enc_b = VK_NULL_HANDLE;
    VkDescriptorSet ds_enc_a = VK_NULL_HANDLE;
};

static void set_err(char *err, size_t errlen, const char *msg) {
    if (err && errlen) snprintf(err, errlen, "%s", msg ? msg : "unknown error");
}

static uint32_t find_mem_type(const VkPhysicalDeviceMemoryProperties &mp, uint32_t bits,
                              VkMemoryPropertyFlags want, VkMemoryPropertyFlags fallback) {
    for (uint32_t i = 0; i < mp.memoryTypeCount; ++i) {
        if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & want) == want) return i;
    }
    for (uint32_t i = 0; i < mp.memoryTypeCount; ++i) {
        if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & fallback) == fallback) return i;
    }
    return UINT32_MAX;
}

static bool make_buf(d3_hdtex_vk *c, Buf &b, VkDeviceSize size, VkBufferUsageFlags usage,
                     VkMemoryPropertyFlags want, VkMemoryPropertyFlags fallback, bool map_it) {
    b.size = size;
    VkBufferCreateInfo ci{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    ci.size = size;
    ci.usage = usage;
    ci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (c->vk.createBuffer(c->dev, &ci, nullptr, &b.buf) != VK_SUCCESS) return false;
    VkMemoryRequirements mr{};
    c->vk.getBufMemReq(c->dev, b.buf, &mr);
    uint32_t mt = find_mem_type(c->mem_props, mr.memoryTypeBits, want, fallback);
    if (mt == UINT32_MAX) return false;
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize = mr.size;
    ai.memoryTypeIndex = mt;
    if (c->vk.allocMem(c->dev, &ai, nullptr, &b.mem) != VK_SUCCESS) return false;
    if (c->vk.bindBufMem(c->dev, b.buf, b.mem, 0) != VK_SUCCESS) return false;
    if (map_it && c->vk.mapMem(c->dev, b.mem, 0, size, 0, &b.mapped) != VK_SUCCESS) return false;
    return true;
}

static void free_buf(d3_hdtex_vk *c, Buf &b) {
    if (!c->dev) return;
    if (b.mapped) { c->vk.unmapMem(c->dev, b.mem); b.mapped = nullptr; }
    if (b.buf) { c->vk.destroyBuffer(c->dev, b.buf, nullptr); b.buf = VK_NULL_HANDLE; }
    if (b.mem) { c->vk.freeMem(c->dev, b.mem, nullptr); b.mem = VK_NULL_HANDLE; }
}

static bool make_pipe(d3_hdtex_vk *c, Pipe &p, const uint32_t *words, size_t word_count,
                      uint32_t num_ssbo, uint32_t pc_bytes) {
    std::vector<VkDescriptorSetLayoutBinding> bs(num_ssbo);
    for (uint32_t i = 0; i < num_ssbo; ++i) {
        bs[i].binding = i;
        bs[i].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        bs[i].descriptorCount = 1;
        bs[i].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    }
    VkDescriptorSetLayoutCreateInfo dci{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
    dci.bindingCount = num_ssbo;
    dci.pBindings = bs.data();
    if (c->vk.createDsl(c->dev, &dci, nullptr, &p.dsl) != VK_SUCCESS) return false;

    VkPushConstantRange pcr{VK_SHADER_STAGE_COMPUTE_BIT, 0, pc_bytes};
    VkPipelineLayoutCreateInfo lci{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    lci.setLayoutCount = 1;
    lci.pSetLayouts = &p.dsl;
    lci.pushConstantRangeCount = pc_bytes ? 1u : 0u;
    lci.pPushConstantRanges = pc_bytes ? &pcr : nullptr;
    if (c->vk.createPipeLayout(c->dev, &lci, nullptr, &p.pl) != VK_SUCCESS) return false;

    VkShaderModuleCreateInfo sci{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
    sci.codeSize = word_count * 4;
    sci.pCode = words;
    if (c->vk.createShader(c->dev, &sci, nullptr, &p.mod) != VK_SUCCESS) return false;

    VkComputePipelineCreateInfo pci{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
    pci.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    pci.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
    pci.stage.module = p.mod;
    pci.stage.pName = "main";
    pci.layout = p.pl;
    return c->vk.createComputePipes(c->dev, VK_NULL_HANDLE, 1, &pci, nullptr, &p.pipe) == VK_SUCCESS;
}

static void free_pipe(d3_hdtex_vk *c, Pipe &p) {
    if (!c->dev) return;
    if (p.pipe) { c->vk.destroyPipe(c->dev, p.pipe, nullptr); p.pipe = VK_NULL_HANDLE; }
    if (p.mod) { c->vk.destroyShader(c->dev, p.mod, nullptr); p.mod = VK_NULL_HANDLE; }
    if (p.pl) { c->vk.destroyPipeLayout(c->dev, p.pl, nullptr); p.pl = VK_NULL_HANDLE; }
    if (p.dsl) { c->vk.destroyDsl(c->dev, p.dsl, nullptr); p.dsl = VK_NULL_HANDLE; }
}

static VkDescriptorSet alloc_and_write(d3_hdtex_vk *c, VkDescriptorSetLayout dsl,
                                       const Buf *const *bufs, uint32_t count) {
    VkDescriptorSet ds = VK_NULL_HANDLE;
    VkDescriptorSetAllocateInfo ai{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    ai.descriptorPool = c->desc_pool;
    ai.descriptorSetCount = 1;
    ai.pSetLayouts = &dsl;
    if (c->vk.allocDescSets(c->dev, &ai, &ds) != VK_SUCCESS) return VK_NULL_HANDLE;

    std::vector<VkDescriptorBufferInfo> bi(count);
    std::vector<VkWriteDescriptorSet> ws(count);
    for (uint32_t i = 0; i < count; ++i) {
        bi[i] = {bufs[i]->buf, 0, VK_WHOLE_SIZE};
        ws[i] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
        ws[i].dstSet = ds;
        ws[i].dstBinding = i;
        ws[i].descriptorCount = 1;
        ws[i].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        ws[i].pBufferInfo = &bi[i];
    }
    c->vk.updateDescSets(c->dev, count, ws.data(), 0, nullptr);
    return ds;
}

static void buf_barrier(d3_hdtex_vk *c, VkPipelineStageFlags src_st, VkPipelineStageFlags dst_st,
                        VkAccessFlags src_ac, VkAccessFlags dst_ac, VkBuffer buf, VkDeviceSize sz = VK_WHOLE_SIZE) {
    VkBufferMemoryBarrier b{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};
    b.srcAccessMask = src_ac;
    b.dstAccessMask = dst_ac;
    b.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.buffer = buf;
    b.offset = 0;
    b.size = sz;
    c->vk.cmdBarrier(c->cmd, src_st, dst_st, 0, 0, nullptr, 1, &b, 0, nullptr);
}

static bool load_vk_api(VkApi &vk, char *err, size_t errlen) {
    vk.lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!vk.lib) { set_err(err, errlen, "dlopen(libvulkan.so) failed"); return false; }
    vk.gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(vk.lib, "vkGetInstanceProcAddr"));
    vk.gdpa = reinterpret_cast<PFN_vkGetDeviceProcAddr>(dlsym(vk.lib, "vkGetDeviceProcAddr"));
    if (!vk.gipa || !vk.gdpa) { set_err(err, errlen, "Vulkan GetProcAddr missing"); return false; }
    vk.createInstance = reinterpret_cast<PFN_vkCreateInstance>(vk.gipa(VK_NULL_HANDLE, "vkCreateInstance"));
    if (!vk.createInstance) { set_err(err, errlen, "vkCreateInstance missing"); return false; }
    return true;
}

template <class T>
static bool resolve_i(const VkApi &vk, VkInstance inst, T &fn, const char *name) {
    fn = reinterpret_cast<T>(vk.gipa(inst, name));
    return fn != nullptr;
}
template <class T>
static bool resolve_d(const VkApi &vk, VkDevice dev, T &fn, const char *name) {
    fn = reinterpret_cast<T>(vk.gdpa(dev, name));
    return fn != nullptr;
}

d3_hdtex_vk_t *d3_hdtex_vk_create(const char *weights_path, char *err, size_t errlen) {
    uint32_t nf = 64, nc = 16;
    uint32_t first_w_h = nf * 9u * 4u, first_b_h = nf, first_p_h = nf;
    uint32_t mid_w_h = nf * 9u * nf, mid_b_h = nf, mid_p_h = nf;
    uint32_t last_w_h = 12u * 9u * nf, last_b_h = 16u;
    std::vector<uint8_t> w_data(64, 0);
    size_t w_bytes = w_data.size();
    bool has_weights = (weights_path && *weights_path);

    if (has_weights) {
        FILE *wf = fopen(weights_path, "rb");
        if (!wf) { set_err(err, errlen, "cannot open d3_sr2x.bin"); return nullptr; }
        fseek(wf, 0, SEEK_END);
        long fsz = ftell(wf);
        rewind(wf);
        SrHeader hdr{};
        if (fsz <= long(sizeof(hdr)) || fread(&hdr, 1, sizeof(hdr), wf) != sizeof(hdr) ||
            hdr.magic != 0x58325253u || hdr.version != 1u || hdr.upscale != 2u ||
            hdr.num_feat < 16u || (hdr.num_feat & 15u) != 0u || hdr.num_conv < 1u) {
            fclose(wf);
            set_err(err, errlen, "invalid d3_sr2x.bin header");
            return nullptr;
        }
        nf = hdr.num_feat; nc = hdr.num_conv;
        first_w_h = nf * 9u * 4u; first_b_h = nf; first_p_h = nf;
        mid_w_h = nf * 9u * nf; mid_b_h = nf; mid_p_h = nf;
        last_w_h = 12u * 9u * nf; last_b_h = 16u;
        const uint32_t total_halfs = first_w_h + first_b_h + first_p_h +
                                     nc * (mid_w_h + mid_b_h + mid_p_h) + last_w_h + last_b_h;
        w_bytes = size_t(total_halfs) * 2u;
        if (size_t(fsz) != sizeof(hdr) + w_bytes) {
            fclose(wf);
            set_err(err, errlen, "d3_sr2x.bin weight byte count mismatch");
            return nullptr;
        }
        w_data.resize(w_bytes);
        if (fread(w_data.data(), 1, w_bytes, wf) != w_bytes) {
            fclose(wf);
            set_err(err, errlen, "failed reading d3_sr2x.bin weights");
            return nullptr;
        }
        fclose(wf);
    }

    d3_hdtex_vk *c = new d3_hdtex_vk();
    c->num_feat = nf;
    c->num_conv = nc;
    c->w0_u32 = 0;
    c->b0_u32 = c->w0_u32 + first_w_h / 2u;
    c->p0_u32 = c->b0_u32 + first_b_h / 2u;
    const uint32_t mid_base = c->p0_u32 + first_p_h / 2u;
    c->mid_stride_u32 = (mid_w_h + mid_b_h + mid_p_h) / 2u;
    c->mid_b_off_u32 = mid_w_h / 2u;
    c->mid_p_off_u32 = (mid_w_h + mid_b_h) / 2u;
    c->wl_u32 = mid_base + nc * c->mid_stride_u32;
    c->bl_u32 = c->wl_u32 + last_w_h / 2u;

    if (!load_vk_api(c->vk, err, errlen)) { d3_hdtex_vk_destroy(c); return nullptr; }

    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "D3OdinHdTex";
    app.apiVersion = VK_API_VERSION_1_2;
    VkInstanceCreateInfo ici{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ici.pApplicationInfo = &app;
    if (c->vk.createInstance(&ici, nullptr, &c->inst) != VK_SUCCESS) {
        set_err(err, errlen, "vkCreateInstance failed");
        d3_hdtex_vk_destroy(c);
        return nullptr;
    }
    if (!resolve_i(c->vk, c->inst, c->vk.destroyInstance, "vkDestroyInstance") ||
        !resolve_i(c->vk, c->inst, c->vk.enumPhysical, "vkEnumeratePhysicalDevices") ||
        !resolve_i(c->vk, c->inst, c->vk.getProps, "vkGetPhysicalDeviceProperties") ||
        !resolve_i(c->vk, c->inst, c->vk.getQueueProps, "vkGetPhysicalDeviceQueueFamilyProperties") ||
        !resolve_i(c->vk, c->inst, c->vk.getMemProps, "vkGetPhysicalDeviceMemoryProperties") ||
        !resolve_i(c->vk, c->inst, c->vk.createDevice, "vkCreateDevice")) {
        set_err(err, errlen, "missing Vulkan instance functions");
        d3_hdtex_vk_destroy(c);
        return nullptr;
    }

    uint32_t ndev = 0;
    c->vk.enumPhysical(c->inst, &ndev, nullptr);
    if (!ndev) { set_err(err, errlen, "no Vulkan GPU found"); d3_hdtex_vk_destroy(c); return nullptr; }
    std::vector<VkPhysicalDevice> devs(ndev);
    c->vk.enumPhysical(c->inst, &ndev, devs.data());
    for (VkPhysicalDevice d : devs) {
        uint32_t nq = 0;
        c->vk.getQueueProps(d, &nq, nullptr);
        std::vector<VkQueueFamilyProperties> qp(nq);
        c->vk.getQueueProps(d, &nq, qp.data());
        for (uint32_t i = 0; i < nq; ++i) {
            if (qp[i].queueFlags & VK_QUEUE_COMPUTE_BIT) { c->phys = d; c->qfam = i; break; }
        }
        if (c->phys) break;
    }
    if (!c->phys) { set_err(err, errlen, "no compute queue found"); d3_hdtex_vk_destroy(c); return nullptr; }
    c->vk.getMemProps(c->phys, &c->mem_props);

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    qci.queueFamilyIndex = c->qfam;
    qci.queueCount = 1;
    qci.pQueuePriorities = &prio;
    VkPhysicalDeviceShaderFloat16Int8Features f16{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES};
    f16.shaderFloat16 = VK_TRUE;
    VkPhysicalDevice16BitStorageFeatures s16{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_16BIT_STORAGE_FEATURES};
    s16.storageBuffer16BitAccess = VK_TRUE;
    s16.pNext = &f16;
    VkDeviceCreateInfo dci{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    dci.pNext = &s16;
    dci.queueCreateInfoCount = 1;
    dci.pQueueCreateInfos = &qci;
    if (c->vk.createDevice(c->phys, &dci, nullptr, &c->dev) != VK_SUCCESS) {
        set_err(err, errlen, "vkCreateDevice failed");
        d3_hdtex_vk_destroy(c);
        return nullptr;
    }
    if (!resolve_d(c->vk, c->dev, c->vk.destroyDevice, "vkDestroyDevice") ||
        !resolve_d(c->vk, c->dev, c->vk.getQueue, "vkGetDeviceQueue") ||
        !resolve_d(c->vk, c->dev, c->vk.createCmdPool, "vkCreateCommandPool") ||
        !resolve_d(c->vk, c->dev, c->vk.destroyCmdPool, "vkDestroyCommandPool") ||
        !resolve_d(c->vk, c->dev, c->vk.allocCmds, "vkAllocateCommandBuffers") ||
        !resolve_d(c->vk, c->dev, c->vk.beginCmd, "vkBeginCommandBuffer") ||
        !resolve_d(c->vk, c->dev, c->vk.endCmd, "vkEndCommandBuffer") ||
        !resolve_d(c->vk, c->dev, c->vk.resetCmdPool, "vkResetCommandPool") ||
        !resolve_d(c->vk, c->dev, c->vk.queueSubmit, "vkQueueSubmit") ||
        !resolve_d(c->vk, c->dev, c->vk.createFence, "vkCreateFence") ||
        !resolve_d(c->vk, c->dev, c->vk.destroyFence, "vkDestroyFence") ||
        !resolve_d(c->vk, c->dev, c->vk.waitFences, "vkWaitForFences") ||
        !resolve_d(c->vk, c->dev, c->vk.resetFences, "vkResetFences") ||
        !resolve_d(c->vk, c->dev, c->vk.createBuffer, "vkCreateBuffer") ||
        !resolve_d(c->vk, c->dev, c->vk.destroyBuffer, "vkDestroyBuffer") ||
        !resolve_d(c->vk, c->dev, c->vk.getBufMemReq, "vkGetBufferMemoryRequirements") ||
        !resolve_d(c->vk, c->dev, c->vk.allocMem, "vkAllocateMemory") ||
        !resolve_d(c->vk, c->dev, c->vk.freeMem, "vkFreeMemory") ||
        !resolve_d(c->vk, c->dev, c->vk.bindBufMem, "vkBindBufferMemory") ||
        !resolve_d(c->vk, c->dev, c->vk.mapMem, "vkMapMemory") ||
        !resolve_d(c->vk, c->dev, c->vk.unmapMem, "vkUnmapMemory") ||
        !resolve_d(c->vk, c->dev, c->vk.createShader, "vkCreateShaderModule") ||
        !resolve_d(c->vk, c->dev, c->vk.destroyShader, "vkDestroyShaderModule") ||
        !resolve_d(c->vk, c->dev, c->vk.createDsl, "vkCreateDescriptorSetLayout") ||
        !resolve_d(c->vk, c->dev, c->vk.destroyDsl, "vkDestroyDescriptorSetLayout") ||
        !resolve_d(c->vk, c->dev, c->vk.createDescPool, "vkCreateDescriptorPool") ||
        !resolve_d(c->vk, c->dev, c->vk.destroyDescPool, "vkDestroyDescriptorPool") ||
        !resolve_d(c->vk, c->dev, c->vk.allocDescSets, "vkAllocateDescriptorSets") ||
        !resolve_d(c->vk, c->dev, c->vk.updateDescSets, "vkUpdateDescriptorSets") ||
        !resolve_d(c->vk, c->dev, c->vk.createPipeLayout, "vkCreatePipelineLayout") ||
        !resolve_d(c->vk, c->dev, c->vk.destroyPipeLayout, "vkDestroyPipelineLayout") ||
        !resolve_d(c->vk, c->dev, c->vk.createComputePipes, "vkCreateComputePipelines") ||
        !resolve_d(c->vk, c->dev, c->vk.destroyPipe, "vkDestroyPipeline") ||
        !resolve_d(c->vk, c->dev, c->vk.cmdBindPipe, "vkCmdBindPipeline") ||
        !resolve_d(c->vk, c->dev, c->vk.cmdBindDesc, "vkCmdBindDescriptorSets") ||
        !resolve_d(c->vk, c->dev, c->vk.cmdPushConst, "vkCmdPushConstants") ||
        !resolve_d(c->vk, c->dev, c->vk.cmdDispatch, "vkCmdDispatch") ||
        !resolve_d(c->vk, c->dev, c->vk.cmdCopyBuf, "vkCmdCopyBuffer") ||
        !resolve_d(c->vk, c->dev, c->vk.cmdBarrier, "vkCmdPipelineBarrier") ||
        !resolve_d(c->vk, c->dev, c->vk.deviceWaitIdle, "vkDeviceWaitIdle")) {
        set_err(err, errlen, "missing Vulkan device functions");
        d3_hdtex_vk_destroy(c);
        return nullptr;
    }
    c->vk.getQueue(c->dev, c->qfam, 0, &c->queue);

    VkCommandPoolCreateInfo cpci{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    cpci.queueFamilyIndex = c->qfam;
    if (c->vk.createCmdPool(c->dev, &cpci, nullptr, &c->cmd_pool) != VK_SUCCESS) {
        set_err(err, errlen, "vkCreateCommandPool failed"); d3_hdtex_vk_destroy(c); return nullptr;
    }
    VkCommandBufferAllocateInfo cbai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    cbai.commandPool = c->cmd_pool;
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    if (c->vk.allocCmds(c->dev, &cbai, &c->cmd) != VK_SUCCESS) {
        set_err(err, errlen, "vkAllocateCommandBuffers failed"); d3_hdtex_vk_destroy(c); return nullptr;
    }
    VkFenceCreateInfo fci{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    if (c->vk.createFence(c->dev, &fci, nullptr, &c->fence) != VK_SUCCESS) {
        set_err(err, errlen, "vkCreateFence failed"); d3_hdtex_vk_destroy(c); return nullptr;
    }

    const VkDeviceSize feat_bytes = VkDeviceSize(MAX_IN_DIM) * MAX_IN_DIM * (nf / 4u) * 8ull;
    const VkMemoryPropertyFlags dev_only = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
    const VkMemoryPropertyFlags host_rw = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    const VkMemoryPropertyFlags host_cached = host_rw | VK_MEMORY_PROPERTY_HOST_CACHED_BIT;

    Buf stage_w{};
    if (!make_buf(c, stage_w, w_bytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, host_rw, host_rw, true) ||
        !make_buf(c, c->weights, w_bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, dev_only, host_rw, false) ||
        !make_buf(c, c->stage_in, BC_IN_BYTES, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, host_rw, host_rw, true) ||
        !make_buf(c, c->stage_out, STAGE_OUT_BYTES, VK_BUFFER_USAGE_TRANSFER_DST_BIT, host_cached, host_rw, true) ||
        !make_buf(c, c->bc_in, BC_IN_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, dev_only, host_rw, false) ||
        !make_buf(c, c->bc_out, BC_OUT_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT, dev_only, host_rw, false) ||
        !make_buf(c, c->img_a, IMG_BUF_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, dev_only, host_rw, false) ||
        !make_buf(c, c->img_b, IMG_BUF_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, dev_only, host_rw, false) ||
        !make_buf(c, c->feat_a, feat_bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, dev_only, host_rw, false) ||
        !make_buf(c, c->feat_b, feat_bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, dev_only, host_rw, false)) {
        free_buf(c, stage_w);
        set_err(err, errlen, "Vulkan buffer allocation failed");
        d3_hdtex_vk_destroy(c);
        return nullptr;
    }

    memcpy(stage_w.mapped, w_data.data(), w_bytes);
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    c->vk.beginCmd(c->cmd, &bi);
    VkBufferCopy copy{0, 0, w_bytes};
    c->vk.cmdCopyBuf(c->cmd, stage_w.buf, c->weights.buf, 1, &copy);
    c->vk.endCmd(c->cmd);
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.commandBufferCount = 1;
    si.pCommandBuffers = &c->cmd;
    VkResult wr = c->vk.queueSubmit(c->queue, 1, &si, c->fence);
    if (wr == VK_SUCCESS) wr = c->vk.waitFences(c->dev, 1, &c->fence, VK_TRUE, 10000000000ull);
    free_buf(c, stage_w);
    if (wr != VK_SUCCESS) {
        set_err(err, errlen, "failed uploading SR weights"); d3_hdtex_vk_destroy(c); return nullptr;
    }

    if (!make_pipe(c, c->p_bc_dec, k_bc_decode_spv, sizeof(k_bc_decode_spv) / 4, 2, 20) ||
        !make_pipe(c, c->p_sr_fast, k_sr_fast_spv, sizeof(k_sr_fast_spv) / 4, 2, 16) ||
        !make_pipe(c, c->p_sr_norm, k_sr_norm_spv, sizeof(k_sr_norm_spv) / 4, 2, 16) ||
        !make_pipe(c, c->p_sr_first, k_sr_first_spv, sizeof(k_sr_first_spv) / 4, 3, 24) ||
        !make_pipe(c, c->p_sr_mid, k_sr_mid_spv, sizeof(k_sr_mid_spv) / 4, 3, 24) ||
        !make_pipe(c, c->p_sr_last, k_sr_last_spv, sizeof(k_sr_last_spv) / 4, 4, 20) ||
        !make_pipe(c, c->p_mip, k_mip_down_spv, sizeof(k_mip_down_spv) / 4, 2, 16) ||
        !make_pipe(c, c->p_bc_enc, k_bc_encode_spv, sizeof(k_bc_encode_spv) / 4, 2, 20)) {
        set_err(err, errlen, "compute pipeline creation failed");
        d3_hdtex_vk_destroy(c);
        return nullptr;
    }

    VkDescriptorPoolSize dps{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 40};
    VkDescriptorPoolCreateInfo dpci{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    dpci.maxSets = 16;
    dpci.poolSizeCount = 1;
    dpci.pPoolSizes = &dps;
    if (c->vk.createDescPool(c->dev, &dpci, nullptr, &c->desc_pool) != VK_SUCCESS) {
        set_err(err, errlen, "descriptor pool creation failed");
        d3_hdtex_vk_destroy(c);
        return nullptr;
    }

    const Buf *dec_b[] = {&c->bc_in, &c->img_a};
    const Buf *fast_b[] = {&c->img_a, &c->img_b};
    const Buf *first_b[] = {&c->weights, &c->img_a, &c->feat_a};
    const Buf *mid_ab_b[] = {&c->weights, &c->feat_a, &c->feat_b};
    const Buf *mid_ba_b[] = {&c->weights, &c->feat_b, &c->feat_a};
    const Buf *last_a_b[] = {&c->weights, &c->feat_a, &c->img_a, &c->img_b};
    const Buf *last_b_b[] = {&c->weights, &c->feat_b, &c->img_a, &c->img_b};
    const Buf *mip_ba_b[] = {&c->img_b, &c->img_a};
    const Buf *mip_ab_b[] = {&c->img_a, &c->img_b};
    const Buf *enc_b_b[] = {&c->img_b, &c->bc_out};
    const Buf *enc_a_b[] = {&c->img_a, &c->bc_out};

    c->ds_dec = alloc_and_write(c, c->p_bc_dec.dsl, dec_b, 2);
    c->ds_fast = alloc_and_write(c, c->p_sr_fast.dsl, fast_b, 2);
    c->ds_norm = alloc_and_write(c, c->p_sr_norm.dsl, fast_b, 2);
    c->ds_first = alloc_and_write(c, c->p_sr_first.dsl, first_b, 3);
    c->ds_mid_ab = alloc_and_write(c, c->p_sr_mid.dsl, mid_ab_b, 3);
    c->ds_mid_ba = alloc_and_write(c, c->p_sr_mid.dsl, mid_ba_b, 3);
    c->ds_last_a = alloc_and_write(c, c->p_sr_last.dsl, last_a_b, 4);
    c->ds_last_b = alloc_and_write(c, c->p_sr_last.dsl, last_b_b, 4);
    c->ds_mip_ba = alloc_and_write(c, c->p_mip.dsl, mip_ba_b, 2);
    c->ds_mip_ab = alloc_and_write(c, c->p_mip.dsl, mip_ab_b, 2);
    c->ds_enc_b = alloc_and_write(c, c->p_bc_enc.dsl, enc_b_b, 2);
    c->ds_enc_a = alloc_and_write(c, c->p_bc_enc.dsl, enc_a_b, 2);

    if (!c->ds_dec || !c->ds_fast || !c->ds_norm || !c->ds_first || !c->ds_mid_ab || !c->ds_mid_ba ||
        !c->ds_last_a || !c->ds_last_b || !c->ds_mip_ba || !c->ds_mip_ab ||
        !c->ds_enc_b || !c->ds_enc_a) {
        set_err(err, errlen, "descriptor set allocation failed");
        d3_hdtex_vk_destroy(c);
        return nullptr;
    }

    return c;
}

void d3_hdtex_vk_destroy(d3_hdtex_vk_t *c) {
    if (!c) return;
    if (c->dev) c->vk.deviceWaitIdle(c->dev);
    if (c->desc_pool && c->dev) c->vk.destroyDescPool(c->dev, c->desc_pool, nullptr);
    free_pipe(c, c->p_bc_dec);
    free_pipe(c, c->p_sr_fast);
    free_pipe(c, c->p_sr_norm);
    free_pipe(c, c->p_sr_first);
    free_pipe(c, c->p_sr_mid);
    free_pipe(c, c->p_sr_last);
    free_pipe(c, c->p_mip);
    free_pipe(c, c->p_bc_enc);
    free_buf(c, c->weights);
    free_buf(c, c->stage_in);
    free_buf(c, c->stage_out);
    free_buf(c, c->bc_in);
    free_buf(c, c->bc_out);
    free_buf(c, c->img_a);
    free_buf(c, c->img_b);
    free_buf(c, c->feat_a);
    free_buf(c, c->feat_b);
    if (c->fence && c->dev) c->vk.destroyFence(c->dev, c->fence, nullptr);
    if (c->cmd_pool && c->dev) c->vk.destroyCmdPool(c->dev, c->cmd_pool, nullptr);
    if (c->dev) c->vk.destroyDevice(c->dev, nullptr);
    if (c->inst) c->vk.destroyInstance(c->inst, nullptr);
    if (c->vk.lib) dlclose(c->vk.lib);
    delete c;
}

int d3_hdtex_vk_upscale(d3_hdtex_vk_t *c, uint32_t fmt, uint32_t src_w, uint32_t src_h,
                        const void *src_blocks, size_t src_bytes,
                        void *const *out_levels_blocks, const size_t *out_levels_bytes, int out_levels,
                        int mode) {
    if (!c || !src_blocks || !out_levels_blocks || !out_levels_bytes || out_levels < 1 || out_levels > 16) return -1;
    if (src_w == 0 || src_h == 0 || src_w > MAX_IN_DIM || src_h > MAX_IN_DIM) return -1;
    if (src_bytes > BC_IN_BYTES) return -1;

    size_t total_out = 0;
    for (int i = 0; i < out_levels; ++i) total_out += out_levels_bytes[i];
    if (total_out > STAGE_OUT_BYTES) return -1;

    memcpy(c->stage_in.mapped, src_blocks, src_bytes);

    c->vk.resetFences(c->dev, 1, &c->fence);
    c->vk.resetCmdPool(c->dev, c->cmd_pool, 0);

    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    if (c->vk.beginCmd(c->cmd, &bi) != VK_SUCCESS) return -1;

    VkBufferCopy up_cp{0, 0, src_bytes};
    c->vk.cmdCopyBuf(c->cmd, c->stage_in.buf, c->bc_in.buf, 1, &up_cp);
    buf_barrier(c, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT, c->bc_in.buf, src_bytes);

    const uint32_t swb = (src_w + 3u) / 4u, shb = (src_h + 3u) / 4u;
    const uint32_t dec_pc[5] = {src_w, src_h, swb, shb, fmt};
    c->vk.cmdBindPipe(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, c->p_bc_dec.pipe);
    c->vk.cmdBindDesc(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, c->p_bc_dec.pl, 0, 1, &c->ds_dec, 0, nullptr);
    c->vk.cmdPushConst(c->cmd, c->p_bc_dec.pl, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(dec_pc), dec_pc);
    c->vk.cmdDispatch(c->cmd, (src_w + 7u) / 8u, (src_h + 7u) / 8u, 1);

    const VkDeviceSize src_img_bytes = VkDeviceSize(src_w) * src_h * 8ull;
    buf_barrier(c, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT, c->img_a.buf, src_img_bytes);

    if (mode > 0) {
        const uint32_t dst_w = src_w * 2u, dst_h = src_h * 2u;
        const uint32_t fast_pc[4] = {src_w, src_h, dst_w, dst_h};
        const Pipe &sp = (mode == 2) ? c->p_sr_norm : c->p_sr_fast;
        VkDescriptorSet sds = (mode == 2) ? c->ds_norm : c->ds_fast;
        c->vk.cmdBindPipe(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, sp.pipe);
        c->vk.cmdBindDesc(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, sp.pl, 0, 1, &sds, 0, nullptr);
        c->vk.cmdPushConst(c->cmd, sp.pl, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(fast_pc), fast_pc);
        c->vk.cmdDispatch(c->cmd, (dst_w + 7u) / 8u, (dst_h + 7u) / 8u, 1);
    } else {
        const uint32_t wg_x = (src_w + 15u) / 16u;
        const uint32_t wg_y = (src_h + 15u) / 16u;
        const uint32_t first_pc[6] = {src_w, src_h, c->num_feat, c->w0_u32 / 2u, c->b0_u32 / 2u, c->p0_u32 / 2u};
        c->vk.cmdBindPipe(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, c->p_sr_first.pipe);
        c->vk.cmdBindDesc(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, c->p_sr_first.pl, 0, 1, &c->ds_first, 0, nullptr);
        c->vk.cmdPushConst(c->cmd, c->p_sr_first.pl, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(first_pc), first_pc);
        c->vk.cmdDispatch(c->cmd, wg_x, wg_y, c->num_feat / 4u);

        const uint32_t mid_base = c->p0_u32 + c->num_feat / 2u;
        bool feat_in_a = true;
        const VkDeviceSize feat_sz = VkDeviceSize(src_w) * src_h * (c->num_feat / 4u) * 8ull;
        c->vk.cmdBindPipe(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, c->p_sr_mid.pipe);
        for (uint32_t i = 0; i < c->num_conv; ++i) {
            buf_barrier(c, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                        feat_in_a ? c->feat_a.buf : c->feat_b.buf, feat_sz);
            const uint32_t layer_base4 = (mid_base + i * c->mid_stride_u32) / 2u;
            const uint32_t mid_pc[6] = {
                src_w, src_h, c->num_feat,
                layer_base4, layer_base4 + c->mid_b_off_u32 / 2u, layer_base4 + c->mid_p_off_u32 / 2u
            };
            VkDescriptorSet ds = feat_in_a ? c->ds_mid_ab : c->ds_mid_ba;
            c->vk.cmdBindDesc(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, c->p_sr_mid.pl, 0, 1, &ds, 0, nullptr);
            c->vk.cmdPushConst(c->cmd, c->p_sr_mid.pl, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(mid_pc), mid_pc);
            c->vk.cmdDispatch(c->cmd, wg_x, wg_y, c->num_feat / 8u);
            feat_in_a = !feat_in_a;
        }

        buf_barrier(c, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                    feat_in_a ? c->feat_a.buf : c->feat_b.buf, feat_sz);
        const uint32_t last_pc[5] = {src_w, src_h, c->num_feat, c->wl_u32 / 2u, c->bl_u32 / 2u};
        VkDescriptorSet ds_last = feat_in_a ? c->ds_last_a : c->ds_last_b;
        c->vk.cmdBindPipe(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, c->p_sr_last.pipe);
        c->vk.cmdBindDesc(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, c->p_sr_last.pl, 0, 1, &ds_last, 0, nullptr);
        c->vk.cmdPushConst(c->cmd, c->p_sr_last.pl, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(last_pc), last_pc);
        c->vk.cmdDispatch(c->cmd, wg_x, wg_y, 1);
    }

    // Mip chain: sr_last wrote 2*src_w x 2*src_h into img_b.
    uint32_t lw = src_w * 2u, lh = src_h * 2u;
    bool cur_in_b = true;
    VkDeviceSize stage_off = 0;

    for (int lv = 0; lv < out_levels; ++lv) {
        if (lv > 0) {
            const uint32_t pw = lw, ph = lh;
            lw = lw > 1u ? lw / 2u : 1u;
            lh = lh > 1u ? lh / 2u : 1u;
            buf_barrier(c, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                        cur_in_b ? c->img_b.buf : c->img_a.buf, VkDeviceSize(pw) * ph * 8ull);
            const uint32_t mip_pc[4] = {pw, ph, lw, lh};
            VkDescriptorSet ds_mip = cur_in_b ? c->ds_mip_ba : c->ds_mip_ab;
            c->vk.cmdBindPipe(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, c->p_mip.pipe);
            c->vk.cmdBindDesc(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, c->p_mip.pl, 0, 1, &ds_mip, 0, nullptr);
            c->vk.cmdPushConst(c->cmd, c->p_mip.pl, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(mip_pc), mip_pc);
            c->vk.cmdDispatch(c->cmd, (lw + 7u) / 8u, (lh + 7u) / 8u, 1);
            cur_in_b = !cur_in_b;
        }

        buf_barrier(c, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                    cur_in_b ? c->img_b.buf : c->img_a.buf, VkDeviceSize(lw) * lh * 8ull);

        const uint32_t wb = (lw + 3u) / 4u, hb = (lh + 3u) / 4u;
        const uint32_t enc_pc[5] = {lw, lh, wb, hb, fmt};
        VkDescriptorSet ds_enc = cur_in_b ? c->ds_enc_b : c->ds_enc_a;
        c->vk.cmdBindPipe(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, c->p_bc_enc.pipe);
        c->vk.cmdBindDesc(c->cmd, VK_PIPELINE_BIND_POINT_COMPUTE, c->p_bc_enc.pl, 0, 1, &ds_enc, 0, nullptr);
        c->vk.cmdPushConst(c->cmd, c->p_bc_enc.pl, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(enc_pc), enc_pc);
        c->vk.cmdDispatch(c->cmd, (wb + 7u) / 8u, (hb + 7u) / 8u, 1);

        buf_barrier(c, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT, c->bc_out.buf, out_levels_bytes[lv]);
        VkBufferCopy cp{0, stage_off, out_levels_bytes[lv]};
        c->vk.cmdCopyBuf(c->cmd, c->bc_out.buf, c->stage_out.buf, 1, &cp);
        stage_off += out_levels_bytes[lv];
    }

    if (c->vk.endCmd(c->cmd) != VK_SUCCESS) return -1;

    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.commandBufferCount = 1;
    si.pCommandBuffers = &c->cmd;
    if (c->vk.queueSubmit(c->queue, 1, &si, c->fence) != VK_SUCCESS) return -1;
    if (c->vk.waitFences(c->dev, 1, &c->fence, VK_TRUE, 10000000000ull) != VK_SUCCESS) return -1;

    const uint8_t *src = static_cast<const uint8_t *>(c->stage_out.mapped);
    size_t off = 0;
    for (int lv = 0; lv < out_levels; ++lv) {
        memcpy(out_levels_blocks[lv], src + off, out_levels_bytes[lv]);
        off += out_levels_bytes[lv];
    }
    return 0;
}
