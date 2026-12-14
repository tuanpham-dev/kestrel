/*
 * Venus probe worker: the app starts it twice per Venus start, one phase per process, so a vendor
 * driver that dies leaves the app standing.
 *
 *   probe enum   Step 1, identity. Creates a Vulkan instance through the system loader, lists the
 *                physical devices and prints one line each, then "ANSWER": the app reads the answer,
 *                not the exit code (a vendor driver can die at teardown after answering).
 *                  GPU <vendor id hex> <device type number> <device name>
 *   probe ahb    Step 2, route. Creates a device on the first physical device and test-allocates an
 *                AHardwareBuffer-backed image and an exportable sync-fd fence. Prints one line:
 *                  ROUTE direct                  both worked
 *                  ROUTE fallback <reason>       the AHB-specific part failed with the worker alive
 *                  ROUTE failed <reason>         the common path failed (instance/device) with the worker alive
 *                A worker that dies prints nothing; the app treats that as a failed probe.
 *
 * No rendering work is submitted. Exits through _exit so no driver teardown runs.
 */
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#define VK_NO_PROTOTYPES
#define VK_USE_PLATFORM_ANDROID_KHR 1
#include <vulkan/vulkan.h>

static PFN_vkGetInstanceProcAddr gipa;
static PFN_vkGetDeviceProcAddr gdpa;

static void done(int code) { fflush(stdout); fflush(stderr); _exit(code); }

static VkInstance make_instance(void) {
    PFN_vkCreateInstance create = (PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance");
    if (!create) return NULL;
    uint32_t tries[] = { VK_API_VERSION_1_3, VK_API_VERSION_1_1 };
    for (int i = 0; i < 2; i++) {
        VkApplicationInfo app = { .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion = tries[i] };
        VkInstanceCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app };
        VkInstance inst = NULL;
        if (create(&ci, NULL, &inst) == VK_SUCCESS && inst) return inst;
    }
    return NULL;
}

static int load(void) {
    void *h = dlopen("libvulkan.so", RTLD_NOW);
    if (!h) return 0;
    gipa = (PFN_vkGetInstanceProcAddr)(uintptr_t)dlsym(h, "vkGetInstanceProcAddr");
    return gipa != NULL;
}

static int phase_enum(void) {
    VkInstance inst = make_instance();
    if (!inst) { printf("ERROR instance\n"); return 3; }
    PFN_vkEnumeratePhysicalDevices en = (PFN_vkEnumeratePhysicalDevices)gipa(inst, "vkEnumeratePhysicalDevices");
    PFN_vkGetPhysicalDeviceProperties props = (PFN_vkGetPhysicalDeviceProperties)gipa(inst, "vkGetPhysicalDeviceProperties");
    if (!en || !props) { printf("ERROR entry\n"); return 3; }
    VkPhysicalDevice devs[16];
    uint32_t n = 16;
    VkResult r = en(inst, &n, devs);
    if (r != VK_SUCCESS && r != VK_INCOMPLETE) { printf("ERROR enumerate %d\n", r); return 3; }
    for (uint32_t i = 0; i < n; i++) {
        VkPhysicalDeviceProperties p;
        memset(&p, 0, sizeof p);
        props(devs[i], &p);
        printf("GPU %x %d %.255s\n", p.vendorID, (int)p.deviceType, p.deviceName);
    }
    printf("ANSWER\n");
    return 0;
}

static int has_ext(PFN_vkEnumerateDeviceExtensionProperties f, VkPhysicalDevice pd, const char *name) {
    uint32_t n = 0;
    if (f(pd, NULL, &n, NULL) != VK_SUCCESS || n == 0) return 0;
    VkExtensionProperties *e = calloc(n, sizeof *e);
    if (!e) return 0;
    int found = 0;
    if (f(pd, NULL, &n, e) == VK_SUCCESS)
        for (uint32_t i = 0; i < n; i++) if (!strcmp(e[i].extensionName, name)) found = 1;
    free(e);
    return found;
}

static int phase_ahb(void) {
    VkInstance inst = make_instance();
    if (!inst) { printf("ROUTE failed instance\n"); return 0; }
    PFN_vkEnumeratePhysicalDevices en = (PFN_vkEnumeratePhysicalDevices)gipa(inst, "vkEnumeratePhysicalDevices");
    PFN_vkCreateDevice create_dev = (PFN_vkCreateDevice)gipa(inst, "vkCreateDevice");
    PFN_vkGetPhysicalDeviceProperties props = (PFN_vkGetPhysicalDeviceProperties)gipa(inst, "vkGetPhysicalDeviceProperties");
    PFN_vkGetPhysicalDeviceMemoryProperties memprops = (PFN_vkGetPhysicalDeviceMemoryProperties)gipa(inst, "vkGetPhysicalDeviceMemoryProperties");
    PFN_vkEnumerateDeviceExtensionProperties dev_exts = (PFN_vkEnumerateDeviceExtensionProperties)gipa(inst, "vkEnumerateDeviceExtensionProperties");
    PFN_vkGetPhysicalDeviceExternalFenceProperties fence_props = (PFN_vkGetPhysicalDeviceExternalFenceProperties)gipa(inst, "vkGetPhysicalDeviceExternalFenceProperties");
    gdpa = (PFN_vkGetDeviceProcAddr)gipa(inst, "vkGetDeviceProcAddr");
    if (!en || !create_dev || !props || !memprops || !dev_exts || !gdpa) { printf("ROUTE failed entry\n"); return 0; }
    VkPhysicalDevice devs[16];
    uint32_t n = 16;
    VkResult r = en(inst, &n, devs);
    if ((r != VK_SUCCESS && r != VK_INCOMPLETE) || n == 0) { printf("ROUTE failed enumerate\n"); return 0; }
    VkPhysicalDevice pd = devs[0];
    VkPhysicalDeviceProperties pp;
    memset(&pp, 0, sizeof pp);
    props(pd, &pp);
    if (pp.apiVersion < VK_API_VERSION_1_1) { printf("ROUTE fallback api-below-1.1\n"); return 0; }
    if (!has_ext(dev_exts, pd, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME)) { printf("ROUTE fallback no-ahb-extension\n"); return 0; }
    if (!has_ext(dev_exts, pd, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME)) { printf("ROUTE fallback no-queue-family-foreign\n"); return 0; }

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qi = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, .queueFamilyIndex = 0, .queueCount = 1, .pQueuePriorities = &prio };
    const char *use[] = { VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME };
    VkDeviceCreateInfo dci = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .queueCreateInfoCount = 1, .pQueueCreateInfos = &qi,
                               .enabledExtensionCount = 2, .ppEnabledExtensionNames = use };
    VkDevice dev = NULL;
    if (create_dev(pd, &dci, NULL, &dev) != VK_SUCCESS || !dev) { printf("ROUTE failed device\n"); return 0; }

    PFN_vkCreateImage create_image = (PFN_vkCreateImage)gdpa(dev, "vkCreateImage");
    PFN_vkGetImageMemoryRequirements img_reqs = (PFN_vkGetImageMemoryRequirements)gdpa(dev, "vkGetImageMemoryRequirements");
    PFN_vkAllocateMemory alloc = (PFN_vkAllocateMemory)gdpa(dev, "vkAllocateMemory");
    PFN_vkBindImageMemory bind = (PFN_vkBindImageMemory)gdpa(dev, "vkBindImageMemory");
    PFN_vkGetMemoryAndroidHardwareBufferANDROID get_ahb = (PFN_vkGetMemoryAndroidHardwareBufferANDROID)gdpa(dev, "vkGetMemoryAndroidHardwareBufferANDROID");
    PFN_vkCreateFence create_fence = (PFN_vkCreateFence)gdpa(dev, "vkCreateFence");
    if (!create_image || !img_reqs || !alloc || !bind || !get_ahb || !create_fence) { printf("ROUTE fallback missing-entry-points\n"); return 0; }

    VkExternalMemoryImageCreateInfo emi = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID };
    VkImageCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &emi, .imageType = VK_IMAGE_TYPE_2D,
        .format = VK_FORMAT_R8G8B8A8_UNORM, .extent = { 256, 256, 1 }, .mipLevels = 1, .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED };
    VkImage img = VK_NULL_HANDLE;
    if (create_image(dev, &ici, NULL, &img) != VK_SUCCESS) { printf("ROUTE fallback image\n"); return 0; }
    VkMemoryRequirements mr;
    img_reqs(dev, img, &mr);
    VkPhysicalDeviceMemoryProperties mp;
    memprops(pd, &mp);
    uint32_t type = UINT32_MAX;
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
        if ((mr.memoryTypeBits >> i & 1) && (mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)) { type = i; break; }
    if (type == UINT32_MAX) for (uint32_t i = 0; i < mp.memoryTypeCount; i++) if (mr.memoryTypeBits >> i & 1) { type = i; break; }
    if (type == UINT32_MAX) { printf("ROUTE fallback no-memory-type\n"); return 0; }

    VkMemoryDedicatedAllocateInfo ded = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, .image = img };
    VkExportMemoryAllocateInfo exp = { .sType = VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO, .pNext = &ded,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID };
    VkMemoryAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &exp, .allocationSize = mr.size, .memoryTypeIndex = type };
    VkDeviceMemory mem = VK_NULL_HANDLE;
    if (alloc(dev, &ai, NULL, &mem) != VK_SUCCESS) { printf("ROUTE fallback allocate\n"); return 0; }
    if (bind(dev, img, mem, 0) != VK_SUCCESS) { printf("ROUTE fallback bind\n"); return 0; }
    VkMemoryGetAndroidHardwareBufferInfoANDROID gi = { .sType = VK_STRUCTURE_TYPE_MEMORY_GET_ANDROID_HARDWARE_BUFFER_INFO_ANDROID, .memory = mem };
    struct AHardwareBuffer *buf = NULL;
    if (get_ahb(dev, &gi, &buf) != VK_SUCCESS || !buf) { printf("ROUTE fallback export\n"); return 0; }
    void (*release)(struct AHardwareBuffer *) = NULL;
    void *nw = dlopen("libnativewindow.so", RTLD_NOW);
    if (nw) release = (void (*)(struct AHardwareBuffer *))(uintptr_t)dlsym(nw, "AHardwareBuffer_release");
    if (release) release(buf);

    /* the fence the frame will carry: exportable as a sync file */
    if (fence_props) {
        VkPhysicalDeviceExternalFenceInfo fi = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_FENCE_INFO, .handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT };
        VkExternalFenceProperties fp = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_FENCE_PROPERTIES };
        fence_props(pd, &fi, &fp);
        if (!(fp.externalFenceFeatures & VK_EXTERNAL_FENCE_FEATURE_EXPORTABLE_BIT)) { printf("ROUTE fallback fence-not-exportable\n"); return 0; }
    }
    VkExportFenceCreateInfo efi = { .sType = VK_STRUCTURE_TYPE_EXPORT_FENCE_CREATE_INFO, .handleTypes = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT };
    VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, .pNext = &efi };
    VkFence fence = VK_NULL_HANDLE;
    if (create_fence(dev, &fci, NULL, &fence) != VK_SUCCESS) { printf("ROUTE fallback fence\n"); return 0; }
    printf("ROUTE direct\n");
    return 0;
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IONBF, 0);
    if (argc < 2) return 2;
    if (!load()) { printf(!strcmp(argv[1], "ahb") ? "ROUTE failed loader\n" : "ERROR loader\n"); done(argc > 1 && !strcmp(argv[1], "ahb") ? 0 : 3); }
    int rc;
    if (!strcmp(argv[1], "enum")) rc = phase_enum();
    else if (!strcmp(argv[1], "ahb")) rc = phase_ahb();
    else rc = 2;
    done(rc);
}
