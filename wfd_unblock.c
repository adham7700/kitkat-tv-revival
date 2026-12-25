#define RTLD_LAZY 1
#define PROT_READ 1
#define PROT_WRITE 2

extern void *dlopen(const char *filename, int flag);
extern void *dlsym(void *handle, const char *symbol);
extern int mkdir(const char *pathname, unsigned int mode);
extern int chmod(const char *pathname, unsigned int mode);
extern int access(const char *pathname, int mode);
extern int usleep(unsigned int usec);
extern int mprotect(void *addr, unsigned long len, int prot);
extern long write(int fd, const void *buf, unsigned long count);

typedef unsigned char (*init_fn_t)(void *this_ptr, char *ip, int port, void *cb);
typedef unsigned char (*start_fn_t)(void *this_ptr);
typedef void (*ctor_fn_t)(void *this_ptr);
typedef int (*player_fn_t)(void *this_ptr);
typedef int (*get_state_fn_t)(void *this_ptr);

static int g_started = 0;
static int g_in_init = 0;
static int g_in_start = 0;
static void *g_sink = 0;
static player_fn_t g_real_prepare = 0;
static player_fn_t g_real_start = 0;

static void log_msg(const char *msg);
static void *resolve_lib(const char *lib, const char *sym);

unsigned int sleep(unsigned int seconds) {
    if (seconds == 30 && g_sink) {
        log_msg("[wfd_unblock] Holding Miracast session open until disconnect or Ctrl+C...\n");
        get_state_fn_t get_state = (get_state_fn_t)resolve_lib("/system/lib/libwfdisplay.so", "_ZN18RTKWifiDisplaySink8GetStateEv");
        while (1) {
            usleep(500000);
            if (get_state) {
                int st = get_state(g_sink);
                if (st == 8 || st == 0) {
                    log_msg("[wfd_unblock] WFD session ended; exiting cleanly.\n");
                    break;
                }
            }
        }
        return 0;
    }
    usleep(seconds * 1000000U);
    return 0;
}

static void log_msg(const char *msg) {
    unsigned long len = 0;
    while (msg[len]) len++;
    write(2, msg, len);
}

static void log_hex(const char *prefix, int val) {
    char buf[64];
    int i = 0;
    while (prefix[i] && i < 40) { buf[i] = prefix[i]; i++; }
    unsigned int u = (unsigned int)val;
    buf[i++] = '0'; buf[i++] = 'x';
    for (int s = 28; s >= 0; s -= 4) {
        int d = (u >> s) & 0xf;
        buf[i++] = (d < 10) ? ('0' + d) : ('a' + d - 10);
    }
    buf[i++] = '\n';
    write(2, buf, i);
}

static void *resolve_lib(const char *lib, const char *sym) {
    void *h = dlopen(lib, RTLD_LAZY);
    if (!h) return 0;
    return dlsym(h, sym);
}

static int hook_prepare(void *this_ptr) {
    log_msg("[wfd_unblock] RTMediaPlayer::prepare() entered\n");
    int ret = g_real_prepare(this_ptr);
    log_hex("[wfd_unblock] RTMediaPlayer::prepare() ret=", ret);
    return ret;
}

extern void *malloc(unsigned long size);
extern void *memset(void *s, int c, unsigned long n);

typedef struct {
    int width;
    int height;
    int stride;
    int format;
    void *bits;
    unsigned int reserved[6];
} ANativeWindow_Buffer;

static void *g_scc = 0;
static void *g_sc = 0;
static void *g_surf = 0;

static void create_punch_surface(void *player) {
    if (g_surf) return;
    typedef void (*str8_ctor_t)(void *s, const char *cstr);
    typedef void (*scc_ctor_t)(void *scc);
    typedef void (*create_surf_t)(void **out_sp, void *scc, void *name_s8, unsigned int w, unsigned int h, int fmt, unsigned int flags);
    typedef void (*open_tx_t)(void);
    typedef void (*close_tx_t)(int sync);
    typedef int (*set_layer_t)(void *sc, int z);
    typedef void (*get_surf_t)(void **out_sp, void *sc);
    typedef int (*lock_t)(void *surf, ANativeWindow_Buffer *buf, void *rect);
    typedef int (*unlock_t)(void *surf);

    str8_ctor_t str8_ctor = (str8_ctor_t)resolve_lib("/system/lib/libutils.so", "_ZN7android7String8C1EPKc");
    scc_ctor_t scc_ctor = (scc_ctor_t)resolve_lib("/system/lib/libgui.so", "_ZN7android21SurfaceComposerClientC1Ev");
    create_surf_t create_surf = (create_surf_t)resolve_lib("/system/lib/libgui.so", "_ZN7android21SurfaceComposerClient13createSurfaceERKNS_7String8Ejjij");
    open_tx_t open_tx = (open_tx_t)resolve_lib("/system/lib/libgui.so", "_ZN7android21SurfaceComposerClient21openGlobalTransactionEv");
    close_tx_t close_tx = (close_tx_t)resolve_lib("/system/lib/libgui.so", "_ZN7android21SurfaceComposerClient22closeGlobalTransactionEb");
    set_layer_t set_layer = (set_layer_t)resolve_lib("/system/lib/libgui.so", "_ZN7android14SurfaceControl8setLayerEi");
    get_surf_t get_surf = (get_surf_t)resolve_lib("/system/lib/libgui.so", "_ZNK7android14SurfaceControl10getSurfaceEv");
    lock_t surf_lock = (lock_t)resolve_lib("/system/lib/libgui.so", "_ZN7android7Surface4lockEP20ANativeWindow_BufferP5ARect");
    unlock_t surf_unlock = (unlock_t)resolve_lib("/system/lib/libgui.so", "_ZN7android7Surface13unlockAndPostEv");

    if (!str8_ctor || !scc_ctor || !create_surf || !open_tx || !close_tx || !set_layer || !get_surf || !surf_lock || !surf_unlock) {
        log_msg("[wfd_unblock] WARN: missing libgui/libutils symbol for punch surface\n");
        return;
    }

    g_scc = malloc(256);
    memset(g_scc, 0, 256);
    scc_ctor(g_scc);
    typedef void (*inc_strong_t)(void *obj, const void *id);
    inc_strong_t inc_strong = (inc_strong_t)resolve_lib("/system/lib/libutils.so", "_ZNK7android7RefBase9incStrongEPKv");
    if (inc_strong) inc_strong(g_scc, (void *)1);

    void *s8_buf[8] = {0};
    str8_ctor(s8_buf, "wfd_punch");

    void *sc_sp[4] = {0};
    /* 1280x720, PIXEL_FORMAT_RGBA_8888 (1), eOpaque (0x400) */
    create_surf(sc_sp, g_scc, s8_buf, 1280, 720, 1, 0x400);
    g_sc = sc_sp[0];
    if (!g_sc) {
        log_msg("[wfd_unblock] ERROR: createSurface returned NULL\n");
        return;
    }

    open_tx();
    set_layer(g_sc, 999999);
    close_tx(1);

    void *surf_sp[4] = {0};
    get_surf(surf_sp, g_sc);
    g_surf = surf_sp[0];
    if (!g_surf) {
        log_msg("[wfd_unblock] ERROR: getSurface returned NULL\n");
        return;
    }

    ANativeWindow_Buffer buf;
    memset(&buf, 0, sizeof(buf));
    if (surf_lock(g_surf, &buf, 0) == 0 && buf.bits) {
        memset(buf.bits, 0, (unsigned long)buf.stride * (unsigned long)buf.height * 4UL);
        surf_unlock(g_surf);
        log_msg("[wfd_unblock] Created 1280x720 transparent OSD punch-through layer!\n");
    } else {
        log_msg("[wfd_unblock] ERROR: Surface::lock failed\n");
    }
    (void)player;
}

static int hook_pstart(void *this_ptr) {
    log_msg("[wfd_unblock] RTMediaPlayer::start() entered\n");
    int ret = g_real_start(this_ptr);
    log_hex("[wfd_unblock] RTMediaPlayer::start() ret=", ret);
    typedef int (*layout_fn_t)(void *p, int x, int y, int w, int h, int a, int b);
    layout_fn_t layout_fn = (layout_fn_t)resolve_lib("/system/lib/libmediaplayerservice.so", "_ZN7android13RTMediaPlayer13setLayoutInfoEiiiiii");
    if (layout_fn) {
        int lret = layout_fn(this_ptr, 0, 0, 1280, 720, 0, 0);
        log_hex("[wfd_unblock] setLayoutInfo(0,0,1280,720) ret=", lret);
    }
    player_fn_t disp_fn = (player_fn_t)resolve_lib("/system/lib/libmediaplayerservice.so", "_ZN7android13RTMediaPlayer13setDispWindowEv");
    if (disp_fn) {
        int dret = disp_fn(this_ptr);
        log_hex("[wfd_unblock] setDispWindow() ret=", dret);
    }
    return ret;
}

typedef void (*ps_self_fn_t)(void **out_sp);
typedef void (*ps_start_fn_t)(void *ps);

static void start_binder_pool(void) {
    ps_self_fn_t self_fn = (ps_self_fn_t)resolve_lib("/system/lib/libbinder.so", "_ZN7android12ProcessState4selfEv");
    ps_start_fn_t start_fn = (ps_start_fn_t)resolve_lib("/system/lib/libbinder.so", "_ZN7android12ProcessState15startThreadPoolEv");
    if (self_fn && start_fn) {
        void *sp_buf[4] = {0, 0, 0, 0};
        self_fn(sp_buf);
        if (sp_buf[0]) {
            start_fn(sp_buf[0]);
            log_msg("[wfd_unblock] Started Binder thread pool!\n");
        }
    }
}

void _ZN7android13RTMediaPlayerC1Ev(void *this_ptr) {
    start_binder_pool();
    ctor_fn_t real_ctor = (ctor_fn_t)resolve_lib("/system/lib/libmediaplayerservice.so", "_ZN7android13RTMediaPlayerC1Ev");
    if (!real_ctor) return;
    real_ctor(this_ptr);
    unsigned int *vt = *(unsigned int **)this_ptr;
    if (vt && !g_real_prepare) {
        unsigned int page = ((unsigned int)vt) & ~0xfffU;
        if (mprotect((void *)page, 8192, PROT_READ | PROT_WRITE) == 0) {
            g_real_prepare = (player_fn_t)vt[13]; /* 0x34 / 4 */
            g_real_start   = (player_fn_t)vt[15]; /* 0x3c / 4 */
            vt[13] = (unsigned int)hook_prepare;
            vt[15] = (unsigned int)hook_pstart;
            log_msg("[wfd_unblock] Patched RTMediaPlayer vtable prepare/start\n");
        }
    }
}

unsigned char _ZN18RTKWifiDisplaySink5StartEv(void *this_ptr) {
    if (g_in_start) return 0;
    if (g_started) {
        log_msg("[wfd_unblock] Start() already triggered; skipping\n");
        return 1;
    }
    start_fn_t real_start = (start_fn_t)resolve_lib("/system/lib/libwfdisplay.so", "_ZN18RTKWifiDisplaySink5StartEv");
    if (!real_start || real_start == _ZN18RTKWifiDisplaySink5StartEv) {
        log_msg("[wfd_unblock] ERROR: bad Start() resolution\n");
        return 0;
    }
    g_started = 1;
    g_in_start = 1;
    log_msg("[wfd_unblock] Invoking real RTKWifiDisplaySink::Start()\n");
    unsigned char ret = real_start(this_ptr);
    g_in_start = 0;
    log_msg(ret ? "[wfd_unblock] Start() returned true\n" : "[wfd_unblock] Start() returned false\n");
    return ret;
}

unsigned char _ZN18RTKWifiDisplaySink4InitEPciP20RTKWifiDisplaySinkCB(void *this_ptr, char *ip, int port, void *cb) {
    if (g_in_init) return 0;
    init_fn_t real_init = (init_fn_t)resolve_lib("/system/lib/libwfdisplay.so", "_ZN18RTKWifiDisplaySink4InitEPciP20RTKWifiDisplaySinkCB");
    if (!real_init || real_init == _ZN18RTKWifiDisplaySink4InitEPciP20RTKWifiDisplaySinkCB) {
        log_msg("[wfd_unblock] ERROR: bad Init() resolution\n");
        return 0;
    }

    mkdir("/tmp/RealtekTmp", 0777);
    chmod("/tmp/RealtekTmp", 0777);
    mkdir("/tmp/wfd", 0777);
    chmod("/tmp/wfd", 0777);

    g_sink = this_ptr;
    g_in_init = 1;
    log_msg("[wfd_unblock] Invoking real RTKWifiDisplaySink::Init()\n");
    unsigned char ret = real_init(this_ptr, ip, port, cb);
    g_in_init = 0;
    if (ret) {
        log_msg("[wfd_unblock] Init() succeeded; triggering Start()\n");
        _ZN18RTKWifiDisplaySink5StartEv(this_ptr);
        log_msg("[wfd_unblock] Waiting for miracast_wifi_source before prepare()...\n");
        for (int i = 0; i < 160; i++) {
            if (access("/tmp/RealtekTmp/miracast_wifi_source", 0) == 0) {
                log_msg("[wfd_unblock] miracast_wifi_source ready! waiting 800ms for PLAY stream...\n");
                usleep(800000);
                break;
            }
            usleep(50000);
        }
    }
    return ret;
}
