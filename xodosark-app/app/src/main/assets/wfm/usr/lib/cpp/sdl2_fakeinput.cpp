// sdl2_fakeinput.cpp
// Standalone LD_PRELOAD shim for native Termux / X11 SDL2 apps (RetroArch, PPSSPP, DuckStation, etc.)
// Reads Linux struct input_event packets from $FAKE_EVDEV_DIR (or $PREFIX/tmp/fake-input)
// and exposes slots event0..event3 via SDL_Joystick, SDL_GameController, and SDL event APIs.
// No libfakeinput.so dependency. The shim creates the placeholder event files itself
// so SDL_NumJoysticks() is deterministic before the writer (Termux:X11) opens them.

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <mutex>
#include <string>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include <vector>

#ifndef BTN_A
#  define BTN_A BTN_SOUTH
#  define BTN_B BTN_EAST
#  define BTN_X BTN_NORTH
#  define BTN_Y BTN_WEST
#endif

#define EXPORT extern "C" __attribute__((visibility("default")))

static constexpr int MAX_SLOTS = 4;
static constexpr size_t EVENT_QUEUE_CAP = 256;

// ---------------------------------------------------------------
// SDL2 ABI types (2.0.x / 2.28+)
// ---------------------------------------------------------------
typedef struct _SDL_Joystick SDL_Joystick;
typedef struct _SDL_GameController SDL_GameController;
typedef int32_t SDL_JoystickID;
typedef uint8_t SDL_bool;
#define SDL_FALSE 0
#define SDL_TRUE  1

typedef struct { uint8_t data[16]; } SDL_JoystickGUID;

typedef enum {
    SDL_JOYSTICK_TYPE_UNKNOWN = 0,
    SDL_JOYSTICK_TYPE_GAMECONTROLLER = 1
} SDL_JoystickType;

typedef enum {
    SDL_JOYSTICK_POWER_UNKNOWN = -1,
    SDL_JOYSTICK_POWER_WIRED = 4
} SDL_JoystickPowerLevel;

typedef enum {
    SDL_CONTROLLER_TYPE_UNKNOWN = 0,
    SDL_CONTROLLER_TYPE_XBOX360 = 1
} SDL_GameControllerType;

typedef enum {
    SDL_CONTROLLER_BINDTYPE_NONE = 0,
    SDL_CONTROLLER_BINDTYPE_BUTTON = 1,
    SDL_CONTROLLER_BINDTYPE_AXIS = 2,
    SDL_CONTROLLER_BINDTYPE_HAT = 3
} SDL_GameControllerBindType;

typedef struct {
    SDL_GameControllerBindType bindType;
    union {
        int button;
        int axis;
        struct { int hat; int hat_mask; } hat;
    } value;
} SDL_GameControllerButtonBind;

// Event type constants
enum {
    SDL_JOYAXISMOTION           = 0x600,
    SDL_JOYHATMOTION            = 0x602,
    SDL_JOYBUTTONDOWN           = 0x603,
    SDL_JOYBUTTONUP             = 0x604,
    SDL_JOYDEVICEADDED          = 0x605,
    SDL_JOYDEVICEREMOVED        = 0x606,
    SDL_CONTROLLERAXISMOTION    = 0x650,
    SDL_CONTROLLERBUTTONDOWN    = 0x651,
    SDL_CONTROLLERBUTTONUP      = 0x652,
    SDL_CONTROLLERDEVICEADDED   = 0x653,
    SDL_CONTROLLERDEVICEREMOVED = 0x654
};

typedef enum {
    SDL_ADDEVENT = 0,
    SDL_PEEKEVENT = 1,
    SDL_GETEVENT = 2
} SDL_eventaction;

typedef struct {
    uint32_t type; uint32_t timestamp; SDL_JoystickID which;
    uint8_t axis; uint8_t pad1; uint8_t pad2; uint8_t pad3;
    int16_t value; uint16_t pad4;
} SDL_JoyAxisEvent;

typedef struct {
    uint32_t type; uint32_t timestamp; SDL_JoystickID which;
    uint8_t hat; uint8_t value; uint8_t pad1; uint8_t pad2;
} SDL_JoyHatEvent;

typedef struct {
    uint32_t type; uint32_t timestamp; SDL_JoystickID which;
    uint8_t button; uint8_t state; uint8_t pad1; uint8_t pad2;
} SDL_JoyButtonEvent;

typedef struct {
    uint32_t type; uint32_t timestamp; int32_t which;
} SDL_JoyDeviceEvent;

typedef struct {
    uint32_t type; uint32_t timestamp; SDL_JoystickID which;
    uint8_t axis; uint8_t pad1; uint8_t pad2; uint8_t pad3;
    int16_t value; uint16_t pad4;
} SDL_ControllerAxisEvent;

typedef struct {
    uint32_t type; uint32_t timestamp; SDL_JoystickID which;
    uint8_t button; uint8_t state; uint8_t pad1; uint8_t pad2;
} SDL_ControllerButtonEvent;

typedef struct {
    uint32_t type; uint32_t timestamp; int32_t which;
} SDL_ControllerDeviceEvent;

// CRITICAL: must be 56 bytes to match real SDL2 ABI.
typedef union {
    uint32_t type;
    SDL_JoyAxisEvent jaxis;
    SDL_JoyHatEvent jhat;
    SDL_JoyButtonEvent jbutton;
    SDL_JoyDeviceEvent jdevice;
    SDL_ControllerAxisEvent caxis;
    SDL_ControllerButtonEvent cbutton;
    SDL_ControllerDeviceEvent cdevice;
    uint8_t padding[56];
} SDL_Event;

static_assert(sizeof(SDL_Event) == 56, "SDL_Event ABI must be 56 bytes");

enum {
    SDL_CONTROLLER_BUTTON_INVALID = -1,
    SDL_CONTROLLER_BUTTON_A = 0,
    SDL_CONTROLLER_BUTTON_B = 1,
    SDL_CONTROLLER_BUTTON_X = 2,
    SDL_CONTROLLER_BUTTON_Y = 3,
    SDL_CONTROLLER_BUTTON_BACK = 4,
    SDL_CONTROLLER_BUTTON_GUIDE = 5,
    SDL_CONTROLLER_BUTTON_START = 6,
    SDL_CONTROLLER_BUTTON_LEFTSTICK = 7,
    SDL_CONTROLLER_BUTTON_RIGHTSTICK = 8,
    SDL_CONTROLLER_BUTTON_LEFTSHOULDER = 9,
    SDL_CONTROLLER_BUTTON_RIGHTSHOULDER = 10,
    SDL_CONTROLLER_BUTTON_DPAD_UP = 11,
    SDL_CONTROLLER_BUTTON_DPAD_DOWN = 12,
    SDL_CONTROLLER_BUTTON_DPAD_LEFT = 13,
    SDL_CONTROLLER_BUTTON_DPAD_RIGHT = 14,
    SDL_CONTROLLER_BUTTON_MAX = 21
};

enum {
    SDL_CONTROLLER_AXIS_INVALID = -1,
    SDL_CONTROLLER_AXIS_LEFTX = 0,
    SDL_CONTROLLER_AXIS_LEFTY = 1,
    SDL_CONTROLLER_AXIS_RIGHTX = 2,
    SDL_CONTROLLER_AXIS_RIGHTY = 3,
    SDL_CONTROLLER_AXIS_TRIGGERLEFT = 4,
    SDL_CONTROLLER_AXIS_TRIGGERRIGHT = 5,
    SDL_CONTROLLER_AXIS_MAX = 6
};

// ---------------------------------------------------------------
// State
// ---------------------------------------------------------------
struct VirtualSlot {
    int slot = 0;
    int fd = -1;
    bool present = false;
    bool open_by_app = false;
    int ref_count = 0;
    SDL_JoystickID instance_id = 1000;
    std::string path;
    std::string name;

    uint8_t buttons[15] = {0};
    int16_t axes[6] = {0};
    uint8_t hat = 0;
};

static std::mutex g_mutex;
static VirtualSlot g_slots[MAX_SLOTS];
static std::deque<SDL_Event> g_event_queue;
static std::string g_fake_dir;
static bool g_initialized = false;
static bool g_vibration_enabled = true;
static void* g_sdl2_handle = nullptr;

// ---------------------------------------------------------------
// Real SDL2 function pointers
// ---------------------------------------------------------------
static int (*real_SDL_NumJoysticks)(void) = nullptr;
static const char* (*real_SDL_JoystickNameForIndex)(int) = nullptr;
static const char* (*real_SDL_JoystickName)(SDL_Joystick*) = nullptr;
static SDL_Joystick* (*real_SDL_JoystickOpen)(int) = nullptr;
static void (*real_SDL_JoystickClose)(SDL_Joystick*) = nullptr;
static SDL_bool (*real_SDL_JoystickGetAttached)(SDL_Joystick*) = nullptr;
static SDL_JoystickID (*real_SDL_JoystickInstanceID)(SDL_Joystick*) = nullptr;
static SDL_JoystickID (*real_SDL_JoystickGetDeviceInstanceID)(int) = nullptr;
static SDL_JoystickGUID (*real_SDL_JoystickGetDeviceGUID)(int) = nullptr;
static SDL_JoystickGUID (*real_SDL_JoystickGetGUID)(SDL_Joystick*) = nullptr;
static int (*real_SDL_JoystickNumAxes)(SDL_Joystick*) = nullptr;
static int (*real_SDL_JoystickNumButtons)(SDL_Joystick*) = nullptr;
static int (*real_SDL_JoystickNumHats)(SDL_Joystick*) = nullptr;
static int (*real_SDL_JoystickNumBalls)(SDL_Joystick*) = nullptr;
static int16_t (*real_SDL_JoystickGetAxis)(SDL_Joystick*, int) = nullptr;
static uint8_t (*real_SDL_JoystickGetButton)(SDL_Joystick*, int) = nullptr;
static uint8_t (*real_SDL_JoystickGetHat)(SDL_Joystick*, int) = nullptr;
static void (*real_SDL_JoystickUpdate)(void) = nullptr;
static int (*real_SDL_JoystickRumble)(SDL_Joystick*, uint16_t, uint16_t, uint32_t) = nullptr;
static uint16_t (*real_SDL_JoystickGetDeviceVendor)(int) = nullptr;
static uint16_t (*real_SDL_JoystickGetDeviceProduct)(int) = nullptr;
static uint16_t (*real_SDL_JoystickGetDeviceProductVersion)(int) = nullptr;
static uint16_t (*real_SDL_JoystickGetVendor)(SDL_Joystick*) = nullptr;
static uint16_t (*real_SDL_JoystickGetProduct)(SDL_Joystick*) = nullptr;
static uint16_t (*real_SDL_JoystickGetProductVersion)(SDL_Joystick*) = nullptr;
static SDL_JoystickType (*real_SDL_JoystickGetDeviceType)(int) = nullptr;
static SDL_JoystickType (*real_SDL_JoystickGetType)(SDL_Joystick*) = nullptr;
static SDL_JoystickPowerLevel (*real_SDL_JoystickCurrentPowerLevel)(SDL_Joystick*) = nullptr;

static SDL_bool (*real_SDL_IsGameController)(int) = nullptr;
static const char* (*real_SDL_GameControllerNameForIndex)(int) = nullptr;
static const char* (*real_SDL_GameControllerName)(SDL_GameController*) = nullptr;
static SDL_GameController* (*real_SDL_GameControllerOpen)(int) = nullptr;
static void (*real_SDL_GameControllerClose)(SDL_GameController*) = nullptr;
static SDL_bool (*real_SDL_GameControllerGetAttached)(SDL_GameController*) = nullptr;
static SDL_Joystick* (*real_SDL_GameControllerGetJoystick)(SDL_GameController*) = nullptr;
static SDL_GameController* (*real_SDL_GameControllerFromInstanceID)(SDL_JoystickID) = nullptr;
static uint8_t (*real_SDL_GameControllerGetButton)(SDL_GameController*, int) = nullptr;
static int16_t (*real_SDL_GameControllerGetAxis)(SDL_GameController*, int) = nullptr;
static void (*real_SDL_GameControllerUpdate)(void) = nullptr;
static int (*real_SDL_GameControllerRumble)(SDL_GameController*, uint16_t, uint16_t, uint32_t) = nullptr;
static SDL_GameControllerType (*real_SDL_GameControllerGetType)(SDL_GameController*) = nullptr;
static SDL_GameControllerType (*real_SDL_GameControllerTypeForIndex)(int) = nullptr;
static SDL_GameControllerButtonBind (*real_SDL_GameControllerGetBindForButton)(SDL_GameController*, int) = nullptr;
static SDL_GameControllerButtonBind (*real_SDL_GameControllerGetBindForAxis)(SDL_GameController*, int) = nullptr;

static int (*real_SDL_PollEvent)(SDL_Event*) = nullptr;
static int (*real_SDL_WaitEventTimeout)(SDL_Event*, int) = nullptr;
static int (*real_SDL_PeepEvents)(SDL_Event*, int, SDL_eventaction, uint32_t, uint32_t) = nullptr;
static void (*real_SDL_PumpEvents)(void) = nullptr;

// ---------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------
template <typename T>
static void resolve_sym(T& fn, const char* name) {
    if (fn) return;
    void* sym = dlsym(RTLD_NEXT, name);
    if (!sym) {
        if (!g_sdl2_handle) {
            g_sdl2_handle = dlopen("libSDL2-2.0.so", RTLD_LAZY | RTLD_NOLOAD);
            if (!g_sdl2_handle)
                g_sdl2_handle = dlopen("libSDL2-2.0.so.0", RTLD_LAZY | RTLD_NOLOAD);
        }
        if (g_sdl2_handle) sym = dlsym(g_sdl2_handle, name);
    }
    fn = reinterpret_cast<T>(sym);
}

static uint32_t get_ticks_ms() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint32_t>(ts.tv_sec * 1000u + ts.tv_nsec / 1000000u);
}

static std::string resolve_fake_dir() {
    const char* env_dir = getenv("FAKE_EVDEV_DIR");
    if (env_dir && env_dir[0]) return std::string(env_dir);

    const char* prefix = getenv("PREFIX");
    if (prefix && prefix[0]) {
        std::string p(prefix);
        while (!p.empty() && p.back() == '/') p.pop_back();
        return p + "/tmp/fake-input";
    }

    const char* home = getenv("HOME");
    if (home && home[0]) {
        std::string h(home);
        while (!h.empty() && h.back() == '/') h.pop_back();
        size_t pos = h.find_last_of('/');
        if (pos != std::string::npos)
            return h.substr(0, pos) + "/usr/tmp/fake-input";
    }
    return "/tmp/fake-input";
}

static void mkdir_p(const std::string& dir) {
    for (size_t i = 1; i <= dir.size(); i++) {
        if (i == dir.size() || dir[i] == '/') {
            std::string sub = dir.substr(0, i);
            if (!sub.empty()) mkdir(sub.c_str(), 0777);
        }
    }
}

static bool slot_file_exists(int slot) {
    struct stat st{};
    return stat(g_slots[slot].path.c_str(), &st) == 0 && st.st_nlink > 0;
}

// Create the placeholder file so SDL_NumJoysticks() is stable before the writer opens it.
static void ensure_slot_file(int slot) {
    const std::string& path = g_slots[slot].path;
    struct stat st{};
    if (stat(path.c_str(), &st) == 0 && st.st_nlink > 0) return;
    mkdir_p(g_fake_dir);
    int fd = open(path.c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd >= 0) close(fd);
}

static void init_shim() {
    if (g_initialized) return;
    g_fake_dir = resolve_fake_dir();
    const char* vib = getenv("FAKE_EVDEV_VIBRATION");
    g_vibration_enabled = (!vib || atoi(vib) != 0);

    for (int i = 0; i < MAX_SLOTS; i++) {
        g_slots[i].slot = i;
        g_slots[i].instance_id = 1000 + i;
        g_slots[i].path = g_fake_dir + "/event" + std::to_string(i);
        g_slots[i].name = "Generic HID Gamepad " + std::to_string(i);
        g_slots[i].present = false;    // NOT stat()ed here; poll_slot_events sets it
    }
    g_initialized = true;
}

static void send_vibration_rumble(uint16_t strong, uint16_t weak, uint32_t duration_ms, uint16_t slot) {
    if (!g_vibration_enabled) return;
    int sock = socket(AF_UNIX, SOCK_STREAM, 0);
    if (sock < 0) return;

    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    const char* name = "winlator_vibration";
    memcpy(addr.sun_path + 1, name, strlen(name));
    socklen_t addrlen = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name);

    if (connect(sock, reinterpret_cast<struct sockaddr*>(&addr), addrlen) == 0) {
        uint16_t data[4] = {
            strong, weak,
            static_cast<uint16_t>(duration_ms > 65535 ? 65535 : duration_ms),
            slot
        };
        send(sock, data, sizeof(data), 0);
    }
    close(sock);
}

static std::vector<int> get_active_slots() {
    init_shim();
    std::vector<int> active;
    for (int i = 0; i < MAX_SLOTS; i++) {
        ensure_slot_file(i);       // guarantee the file exists so the count is stable
        if (slot_file_exists(i)) active.push_back(i);
    }
    return active;
}

static inline SDL_Joystick* make_fake_joy(int slot) {
    return reinterpret_cast<SDL_Joystick*>(static_cast<uintptr_t>(0xFA1E0000u + slot));
}

static inline int get_fake_slot(const void* ptr) {
    uintptr_t v = reinterpret_cast<uintptr_t>(ptr);
    if (v >= 0xFA1E0000u && v < 0xFA1E0000u + MAX_SLOTS)
        return static_cast<int>(v - 0xFA1E0000u);
    return -1;
}

// ---------------------------------------------------------------
// Event emission
// ---------------------------------------------------------------
static void push_event(const SDL_Event& e) {
    g_event_queue.push_back(e);
    while (g_event_queue.size() > EVENT_QUEUE_CAP) g_event_queue.pop_front();
}

static void queue_button_event(VirtualSlot& s, uint8_t btn, uint8_t pressed) {
    if (btn >= 15 || s.buttons[btn] == pressed) return;
    s.buttons[btn] = pressed;

    uint32_t now = get_ticks_ms();
    if (btn < 11) {
        SDL_Event je{};
        je.jbutton.type = pressed ? SDL_JOYBUTTONDOWN : SDL_JOYBUTTONUP;
        je.jbutton.timestamp = now;
        je.jbutton.which = s.instance_id;
        je.jbutton.button = btn;
        je.jbutton.state = pressed;
        push_event(je);
    }

    SDL_Event ce{};
    ce.cbutton.type = pressed ? SDL_CONTROLLERBUTTONDOWN : SDL_CONTROLLERBUTTONUP;
    ce.cbutton.timestamp = now;
    ce.cbutton.which = s.instance_id;
    ce.cbutton.button = btn;
    ce.cbutton.state = pressed;
    push_event(ce);
}

static void queue_axis_event(VirtualSlot& s, uint8_t axis, int16_t val) {
    if (axis >= 6 || s.axes[axis] == val) return;
    s.axes[axis] = val;

    uint32_t now = get_ticks_ms();
    SDL_Event je{};
    je.jaxis.type = SDL_JOYAXISMOTION;
    je.jaxis.timestamp = now;
    je.jaxis.which = s.instance_id;
    je.jaxis.axis = axis;
    je.jaxis.value = val;
    push_event(je);

    SDL_Event ce{};
    ce.caxis.type = SDL_CONTROLLERAXISMOTION;
    ce.caxis.timestamp = now;
    ce.caxis.which = s.instance_id;
    ce.caxis.axis = axis;
    ce.caxis.value = val;
    push_event(ce);
}

static void update_hat_bits(VirtualSlot& s) {
    uint8_t h = 0;
    if (s.buttons[SDL_CONTROLLER_BUTTON_DPAD_UP])    h |= 0x01;
    if (s.buttons[SDL_CONTROLLER_BUTTON_DPAD_RIGHT]) h |= 0x02;
    if (s.buttons[SDL_CONTROLLER_BUTTON_DPAD_DOWN])  h |= 0x04;
    if (s.buttons[SDL_CONTROLLER_BUTTON_DPAD_LEFT])  h |= 0x08;
    if (s.hat != h) {
        s.hat = h;
        SDL_Event je{};
        je.jhat.type = SDL_JOYHATMOTION;
        je.jhat.timestamp = get_ticks_ms();
        je.jhat.which = s.instance_id;
        je.jhat.hat = 0;
        je.jhat.value = h;
        push_event(je);
    }
}

static void apply_input_event(VirtualSlot& s, const struct input_event& ev) {
    if (ev.type == EV_KEY) {
        uint8_t pressed = ev.value ? 1 : 0;
        switch (ev.code) {
            case BTN_A:          queue_button_event(s, SDL_CONTROLLER_BUTTON_A, pressed); break;
            case BTN_B:          queue_button_event(s, SDL_CONTROLLER_BUTTON_B, pressed); break;
            case BTN_X:          queue_button_event(s, SDL_CONTROLLER_BUTTON_X, pressed); break;
            case BTN_Y:          queue_button_event(s, SDL_CONTROLLER_BUTTON_Y, pressed); break;
            case BTN_TL:         queue_button_event(s, SDL_CONTROLLER_BUTTON_LEFTSHOULDER, pressed); break;
            case BTN_TR:         queue_button_event(s, SDL_CONTROLLER_BUTTON_RIGHTSHOULDER, pressed); break;
            case BTN_SELECT:     queue_button_event(s, SDL_CONTROLLER_BUTTON_BACK, pressed); break;
            case BTN_START:      queue_button_event(s, SDL_CONTROLLER_BUTTON_START, pressed); break;
            case BTN_MODE:       queue_button_event(s, SDL_CONTROLLER_BUTTON_GUIDE, pressed); break;
            case BTN_THUMBL:     queue_button_event(s, SDL_CONTROLLER_BUTTON_LEFTSTICK, pressed); break;
            case BTN_THUMBR:     queue_button_event(s, SDL_CONTROLLER_BUTTON_RIGHTSTICK, pressed); break;
            case BTN_DPAD_UP:    queue_button_event(s, SDL_CONTROLLER_BUTTON_DPAD_UP, pressed);    update_hat_bits(s); break;
            case BTN_DPAD_DOWN:  queue_button_event(s, SDL_CONTROLLER_BUTTON_DPAD_DOWN, pressed);  update_hat_bits(s); break;
            case BTN_DPAD_LEFT:  queue_button_event(s, SDL_CONTROLLER_BUTTON_DPAD_LEFT, pressed);  update_hat_bits(s); break;
            case BTN_DPAD_RIGHT: queue_button_event(s, SDL_CONTROLLER_BUTTON_DPAD_RIGHT, pressed); update_hat_bits(s); break;
            default: break;
        }
    } else if (ev.type == EV_ABS) {
        switch (ev.code) {
            case ABS_X:  queue_axis_event(s, SDL_CONTROLLER_AXIS_LEFTX,  static_cast<int16_t>(ev.value)); break;
            case ABS_Y:  queue_axis_event(s, SDL_CONTROLLER_AXIS_LEFTY,  static_cast<int16_t>(ev.value)); break;
            case ABS_RX: queue_axis_event(s, SDL_CONTROLLER_AXIS_RIGHTX, static_cast<int16_t>(ev.value)); break;
            case ABS_RY: queue_axis_event(s, SDL_CONTROLLER_AXIS_RIGHTY, static_cast<int16_t>(ev.value)); break;
            case ABS_BRAKE:
            case ABS_Z: {
                int32_t v = ev.value;
                if (v <= 255) v = (v * 32767) / 255;
                if (v < 0) v = 0;
                if (v > 32767) v = 32767;
                queue_axis_event(s, SDL_CONTROLLER_AXIS_TRIGGERLEFT, static_cast<int16_t>(v));
                break;
            }
            case ABS_GAS:
            case ABS_RZ: {
                int32_t v = ev.value;
                if (v <= 255) v = (v * 32767) / 255;
                if (v < 0) v = 0;
                if (v > 32767) v = 32767;
                queue_axis_event(s, SDL_CONTROLLER_AXIS_TRIGGERRIGHT, static_cast<int16_t>(v));
                break;
            }
            case ABS_HAT0X:
                queue_button_event(s, SDL_CONTROLLER_BUTTON_DPAD_LEFT,  (ev.value < 0) ? 1 : 0);
                queue_button_event(s, SDL_CONTROLLER_BUTTON_DPAD_RIGHT, (ev.value > 0) ? 1 : 0);
                update_hat_bits(s);
                break;
            case ABS_HAT0Y:
                queue_button_event(s, SDL_CONTROLLER_BUTTON_DPAD_UP,   (ev.value < 0) ? 1 : 0);
                queue_button_event(s, SDL_CONTROLLER_BUTTON_DPAD_DOWN, (ev.value > 0) ? 1 : 0);
                update_hat_bits(s);
                break;
            default: break;
        }
    }
}

static void emit_device_added(VirtualSlot& s, int real_count) {
    int active_before = 0;
    for (int j = 0; j < s.slot; j++) if (g_slots[j].present) active_before++;
    int dev_idx = real_count + active_before;
    uint32_t now = get_ticks_ms();

    SDL_Event jadd{};
    jadd.jdevice.type = SDL_JOYDEVICEADDED;
    jadd.jdevice.timestamp = now;
    jadd.jdevice.which = dev_idx;
    push_event(jadd);

    SDL_Event cadd{};
    cadd.cdevice.type = SDL_CONTROLLERDEVICEADDED;
    cadd.cdevice.timestamp = now;
    cadd.cdevice.which = dev_idx;
    push_event(cadd);
}

static void emit_device_removed(VirtualSlot& s) {
    uint32_t now = get_ticks_ms();
    SDL_Event jrem{};
    jrem.jdevice.type = SDL_JOYDEVICEREMOVED;
    jrem.jdevice.timestamp = now;
    jrem.jdevice.which = s.instance_id;
    push_event(jrem);

    SDL_Event crem{};
    crem.cdevice.type = SDL_CONTROLLERDEVICEREMOVED;
    crem.cdevice.timestamp = now;
    crem.cdevice.which = s.instance_id;
    push_event(crem);
}

static void poll_slot_events(VirtualSlot& s, int real_count) {
    struct stat st{};
    bool exists_now = (stat(s.path.c_str(), &st) == 0 && st.st_nlink > 0);

    if (exists_now && !s.present) {
        s.present = true;
        emit_device_added(s, real_count);
    } else if (!exists_now && s.present) {
        s.present = false;
        if (s.fd >= 0) { close(s.fd); s.fd = -1; }
        memset(s.buttons, 0, sizeof(s.buttons));
        memset(s.axes, 0, sizeof(s.axes));
        s.hat = 0;
        emit_device_removed(s);
        return;
    }

    if (!exists_now) return;

    if (s.fd < 0) {
        s.fd = open(s.path.c_str(), O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (s.fd < 0) return;
        if (st.st_size > static_cast<off_t>(sizeof(struct input_event) * 64)) {
            lseek(s.fd, st.st_size - static_cast<off_t>(sizeof(struct input_event) * 64), SEEK_SET);
        }
    } else {
        struct stat fd_st{};
        if (fstat(s.fd, &fd_st) < 0 || fd_st.st_ino != st.st_ino || fd_st.st_nlink == 0) {
            close(s.fd);
            s.fd = open(s.path.c_str(), O_RDONLY | O_NONBLOCK | O_CLOEXEC);
            if (s.fd < 0) return;
        }
    }

    struct input_event ev_buf[64];
    for (;;) {
        ssize_t n = read(s.fd, ev_buf, sizeof(ev_buf));
        if (n <= 0) break;
        size_t count = static_cast<size_t>(n) / sizeof(struct input_event);
        for (size_t i = 0; i < count; i++) apply_input_event(s, ev_buf[i]);
    }
}

static void update_all_slots_locked() {
    init_shim();
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (real_count < 0) real_count = 0;

    for (int i = 0; i < MAX_SLOTS; i++) poll_slot_events(g_slots[i], real_count);
    while (g_event_queue.size() > EVENT_QUEUE_CAP) g_event_queue.pop_front();
}

// ---------------------------------------------------------------
// SDL_Joystick API
// ---------------------------------------------------------------
EXPORT int SDL_NumJoysticks(void) {
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (real_count < 0) real_count = 0;

    std::lock_guard<std::mutex> lock(g_mutex);
    // get_active_slots() now guarantees the files exist → stable count.
    return real_count + static_cast<int>(get_active_slots().size());
}

EXPORT const char* SDL_JoystickNameForIndex(int device_index) {
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    resolve_sym(real_SDL_JoystickNameForIndex, "SDL_JoystickNameForIndex");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (real_count < 0) real_count = 0;

    if (device_index < real_count)
        return real_SDL_JoystickNameForIndex ? real_SDL_JoystickNameForIndex(device_index) : nullptr;

    std::lock_guard<std::mutex> lock(g_mutex);
    auto active = get_active_slots();
    int fake_idx = device_index - real_count;
    if (fake_idx >= 0 && fake_idx < static_cast<int>(active.size()))
        return g_slots[active[fake_idx]].name.c_str();
    return nullptr;
}

EXPORT const char* SDL_JoystickName(SDL_Joystick* joystick) {
    int slot = get_fake_slot(joystick);
    if (slot >= 0) {
        std::lock_guard<std::mutex> lock(g_mutex);
        return g_slots[slot].name.c_str();
    }
    resolve_sym(real_SDL_JoystickName, "SDL_JoystickName");
    return real_SDL_JoystickName ? real_SDL_JoystickName(joystick) : nullptr;
}

EXPORT SDL_Joystick* SDL_JoystickOpen(int device_index) {
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    resolve_sym(real_SDL_JoystickOpen, "SDL_JoystickOpen");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (real_count < 0) real_count = 0;

    if (device_index < real_count)
        return real_SDL_JoystickOpen ? real_SDL_JoystickOpen(device_index) : nullptr;

    std::lock_guard<std::mutex> lock(g_mutex);
    auto active = get_active_slots();
    int fake_idx = device_index - real_count;
    if (fake_idx >= 0 && fake_idx < static_cast<int>(active.size())) {
        int slot = active[fake_idx];
        g_slots[slot].open_by_app = true;
        g_slots[slot].ref_count++;
        poll_slot_events(g_slots[slot], real_count);
        return make_fake_joy(slot);
    }
    return nullptr;
}

EXPORT void SDL_JoystickClose(SDL_Joystick* joystick) {
    int slot = get_fake_slot(joystick);
    if (slot >= 0) {
        std::lock_guard<std::mutex> lock(g_mutex);
        if (g_slots[slot].ref_count > 0) g_slots[slot].ref_count--;
        if (g_slots[slot].ref_count == 0) {
            g_slots[slot].open_by_app = false;
            if (g_slots[slot].fd >= 0) { close(g_slots[slot].fd); g_slots[slot].fd = -1; }
        }
        return;
    }
    resolve_sym(real_SDL_JoystickClose, "SDL_JoystickClose");
    if (real_SDL_JoystickClose) real_SDL_JoystickClose(joystick);
}

EXPORT SDL_bool SDL_JoystickGetAttached(SDL_Joystick* joystick) {
    int slot = get_fake_slot(joystick);
    if (slot >= 0) {
        std::lock_guard<std::mutex> lock(g_mutex);
        return slot_file_exists(slot) ? SDL_TRUE : SDL_FALSE;
    }
    resolve_sym(real_SDL_JoystickGetAttached, "SDL_JoystickGetAttached");
    return real_SDL_JoystickGetAttached ? real_SDL_JoystickGetAttached(joystick) : SDL_FALSE;
}

EXPORT SDL_JoystickID SDL_JoystickInstanceID(SDL_Joystick* joystick) {
    int slot = get_fake_slot(joystick);
    if (slot >= 0) { std::lock_guard<std::mutex> lock(g_mutex); return g_slots[slot].instance_id; }
    resolve_sym(real_SDL_JoystickInstanceID, "SDL_JoystickInstanceID");
    return real_SDL_JoystickInstanceID ? real_SDL_JoystickInstanceID(joystick) : -1;
}

EXPORT SDL_JoystickID SDL_JoystickGetDeviceInstanceID(int device_index) {
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    resolve_sym(real_SDL_JoystickGetDeviceInstanceID, "SDL_JoystickGetDeviceInstanceID");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (real_count < 0) real_count = 0;

    if (device_index < real_count)
        return real_SDL_JoystickGetDeviceInstanceID ? real_SDL_JoystickGetDeviceInstanceID(device_index) : -1;

    std::lock_guard<std::mutex> lock(g_mutex);
    auto active = get_active_slots();
    int fake_idx = device_index - real_count;
    if (fake_idx >= 0 && fake_idx < static_cast<int>(active.size()))
        return g_slots[active[fake_idx]].instance_id;
    return -1;
}

static SDL_JoystickGUID make_xbox_guid(int slot) {
    SDL_JoystickGUID guid{};
    uint8_t base[16] = {
        0x03, 0x00, 0x00, 0x00,
        0x5e, 0x04, 0x00, 0x00,
        0x8e, 0x02, 0x00, 0x00,
        0x10, 0x01, 0x00, static_cast<uint8_t>(slot)
    };
    memcpy(guid.data, base, 16);
    return guid;
}

EXPORT SDL_JoystickGUID SDL_JoystickGetDeviceGUID(int device_index) {
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    resolve_sym(real_SDL_JoystickGetDeviceGUID, "SDL_JoystickGetDeviceGUID");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (real_count < 0) real_count = 0;

    if (device_index < real_count)
        return real_SDL_JoystickGetDeviceGUID ? real_SDL_JoystickGetDeviceGUID(device_index) : SDL_JoystickGUID{};

    std::lock_guard<std::mutex> lock(g_mutex);
    auto active = get_active_slots();
    int fake_idx = device_index - real_count;
    if (fake_idx >= 0 && fake_idx < static_cast<int>(active.size()))
        return make_xbox_guid(active[fake_idx]);
    return SDL_JoystickGUID{};
}

EXPORT SDL_JoystickGUID SDL_JoystickGetGUID(SDL_Joystick* joystick) {
    int slot = get_fake_slot(joystick);
    if (slot >= 0) return make_xbox_guid(slot);
    resolve_sym(real_SDL_JoystickGetGUID, "SDL_JoystickGetGUID");
    return real_SDL_JoystickGetGUID ? real_SDL_JoystickGetGUID(joystick) : SDL_JoystickGUID{};
}

EXPORT uint16_t SDL_JoystickGetDeviceVendor(int device_index) {
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    resolve_sym(real_SDL_JoystickGetDeviceVendor, "SDL_JoystickGetDeviceVendor");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (device_index < real_count)
        return real_SDL_JoystickGetDeviceVendor ? real_SDL_JoystickGetDeviceVendor(device_index) : 0;
    return 0x045e;
}

EXPORT uint16_t SDL_JoystickGetDeviceProduct(int device_index) {
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    resolve_sym(real_SDL_JoystickGetDeviceProduct, "SDL_JoystickGetDeviceProduct");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (device_index < real_count)
        return real_SDL_JoystickGetDeviceProduct ? real_SDL_JoystickGetDeviceProduct(device_index) : 0;
    return 0x028e;
}

EXPORT uint16_t SDL_JoystickGetDeviceProductVersion(int device_index) {
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    resolve_sym(real_SDL_JoystickGetDeviceProductVersion, "SDL_JoystickGetDeviceProductVersion");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (device_index < real_count)
        return real_SDL_JoystickGetDeviceProductVersion ? real_SDL_JoystickGetDeviceProductVersion(device_index) : 0;
    return 0x0110;
}

EXPORT uint16_t SDL_JoystickGetVendor(SDL_Joystick* joystick) {
    if (get_fake_slot(joystick) >= 0) return 0x045e;
    resolve_sym(real_SDL_JoystickGetVendor, "SDL_JoystickGetVendor");
    return real_SDL_JoystickGetVendor ? real_SDL_JoystickGetVendor(joystick) : 0;
}

EXPORT uint16_t SDL_JoystickGetProduct(SDL_Joystick* joystick) {
    if (get_fake_slot(joystick) >= 0) return 0x028e;
    resolve_sym(real_SDL_JoystickGetProduct, "SDL_JoystickGetProduct");
    return real_SDL_JoystickGetProduct ? real_SDL_JoystickGetProduct(joystick) : 0;
}

EXPORT uint16_t SDL_JoystickGetProductVersion(SDL_Joystick* joystick) {
    if (get_fake_slot(joystick) >= 0) return 0x0110;
    resolve_sym(real_SDL_JoystickGetProductVersion, "SDL_JoystickGetProductVersion");
    return real_SDL_JoystickGetProductVersion ? real_SDL_JoystickGetProductVersion(joystick) : 0;
}

EXPORT SDL_JoystickType SDL_JoystickGetDeviceType(int device_index) {
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    resolve_sym(real_SDL_JoystickGetDeviceType, "SDL_JoystickGetDeviceType");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (device_index < real_count)
        return real_SDL_JoystickGetDeviceType ? real_SDL_JoystickGetDeviceType(device_index) : SDL_JOYSTICK_TYPE_UNKNOWN;
    return SDL_JOYSTICK_TYPE_GAMECONTROLLER;
}

EXPORT SDL_JoystickType SDL_JoystickGetType(SDL_Joystick* joystick) {
    if (get_fake_slot(joystick) >= 0) return SDL_JOYSTICK_TYPE_GAMECONTROLLER;
    resolve_sym(real_SDL_JoystickGetType, "SDL_JoystickGetType");
    return real_SDL_JoystickGetType ? real_SDL_JoystickGetType(joystick) : SDL_JOYSTICK_TYPE_UNKNOWN;
}

EXPORT SDL_JoystickPowerLevel SDL_JoystickCurrentPowerLevel(SDL_Joystick* joystick) {
    if (get_fake_slot(joystick) >= 0) return SDL_JOYSTICK_POWER_WIRED;
    resolve_sym(real_SDL_JoystickCurrentPowerLevel, "SDL_JoystickCurrentPowerLevel");
    return real_SDL_JoystickCurrentPowerLevel ? real_SDL_JoystickCurrentPowerLevel(joystick) : SDL_JOYSTICK_POWER_UNKNOWN;
}

EXPORT int SDL_JoystickNumAxes(SDL_Joystick* joystick) {
    if (get_fake_slot(joystick) >= 0) return 6;
    resolve_sym(real_SDL_JoystickNumAxes, "SDL_JoystickNumAxes");
    return real_SDL_JoystickNumAxes ? real_SDL_JoystickNumAxes(joystick) : 0;
}

EXPORT int SDL_JoystickNumButtons(SDL_Joystick* joystick) {
    if (get_fake_slot(joystick) >= 0) return 11;
    resolve_sym(real_SDL_JoystickNumButtons, "SDL_JoystickNumButtons");
    return real_SDL_JoystickNumButtons ? real_SDL_JoystickNumButtons(joystick) : 0;
}

EXPORT int SDL_JoystickNumHats(SDL_Joystick* joystick) {
    if (get_fake_slot(joystick) >= 0) return 1;
    resolve_sym(real_SDL_JoystickNumHats, "SDL_JoystickNumHats");
    return real_SDL_JoystickNumHats ? real_SDL_JoystickNumHats(joystick) : 0;
}

EXPORT int SDL_JoystickNumBalls(SDL_Joystick* joystick) {
    if (get_fake_slot(joystick) >= 0) return 0;
    resolve_sym(real_SDL_JoystickNumBalls, "SDL_JoystickNumBalls");
    return real_SDL_JoystickNumBalls ? real_SDL_JoystickNumBalls(joystick) : 0;
}

EXPORT int16_t SDL_JoystickGetAxis(SDL_Joystick* joystick, int axis) {
    int slot = get_fake_slot(joystick);
    if (slot >= 0) {
        std::lock_guard<std::mutex> lock(g_mutex);
        return (axis >= 0 && axis < 6) ? g_slots[slot].axes[axis] : 0;
    }
    resolve_sym(real_SDL_JoystickGetAxis, "SDL_JoystickGetAxis");
    return real_SDL_JoystickGetAxis ? real_SDL_JoystickGetAxis(joystick, axis) : 0;
}

EXPORT uint8_t SDL_JoystickGetButton(SDL_Joystick* joystick, int button) {
    int slot = get_fake_slot(joystick);
    if (slot >= 0) {
        std::lock_guard<std::mutex> lock(g_mutex);
        return (button >= 0 && button < 11) ? g_slots[slot].buttons[button] : 0;
    }
    resolve_sym(real_SDL_JoystickGetButton, "SDL_JoystickGetButton");
    return real_SDL_JoystickGetButton ? real_SDL_JoystickGetButton(joystick, button) : 0;
}

EXPORT uint8_t SDL_JoystickGetHat(SDL_Joystick* joystick, int hat) {
    int slot = get_fake_slot(joystick);
    if (slot >= 0) {
        std::lock_guard<std::mutex> lock(g_mutex);
        return (hat == 0) ? g_slots[slot].hat : 0;
    }
    resolve_sym(real_SDL_JoystickGetHat, "SDL_JoystickGetHat");
    return real_SDL_JoystickGetHat ? real_SDL_JoystickGetHat(joystick, hat) : 0;
}

EXPORT void SDL_JoystickUpdate(void) {
    resolve_sym(real_SDL_JoystickUpdate, "SDL_JoystickUpdate");
    if (real_SDL_JoystickUpdate) real_SDL_JoystickUpdate();

    std::lock_guard<std::mutex> lock(g_mutex);
    update_all_slots_locked();
}

EXPORT int SDL_JoystickRumble(SDL_Joystick* joystick, uint16_t low_frequency_rumble, uint16_t high_frequency_rumble, uint32_t duration_ms) {
    int slot = get_fake_slot(joystick);
    if (slot >= 0) {
        send_vibration_rumble(low_frequency_rumble, high_frequency_rumble, duration_ms, static_cast<uint16_t>(slot));
        return 0;
    }
    resolve_sym(real_SDL_JoystickRumble, "SDL_JoystickRumble");
    return real_SDL_JoystickRumble ? real_SDL_JoystickRumble(joystick, low_frequency_rumble, high_frequency_rumble, duration_ms) : -1;
}

// ---------------------------------------------------------------
// SDL_GameController API
// ---------------------------------------------------------------
EXPORT SDL_bool SDL_IsGameController(int joystick_index) {
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    resolve_sym(real_SDL_IsGameController, "SDL_IsGameController");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (real_count < 0) real_count = 0;

    if (joystick_index < real_count)
        return real_SDL_IsGameController ? real_SDL_IsGameController(joystick_index) : SDL_FALSE;

    std::lock_guard<std::mutex> lock(g_mutex);
    auto active = get_active_slots();
    int fake_idx = joystick_index - real_count;
    return (fake_idx >= 0 && fake_idx < static_cast<int>(active.size())) ? SDL_TRUE : SDL_FALSE;
}

EXPORT const char* SDL_GameControllerNameForIndex(int joystick_index) {
    return SDL_JoystickNameForIndex(joystick_index);
}

EXPORT const char* SDL_GameControllerName(SDL_GameController* gamecontroller) {
    int slot = get_fake_slot(gamecontroller);
    if (slot >= 0) {
        std::lock_guard<std::mutex> lock(g_mutex);
        return g_slots[slot].name.c_str();
    }
    resolve_sym(real_SDL_GameControllerName, "SDL_GameControllerName");
    return real_SDL_GameControllerName ? real_SDL_GameControllerName(gamecontroller) : nullptr;
}

EXPORT SDL_GameController* SDL_GameControllerOpen(int joystick_index) {
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    resolve_sym(real_SDL_GameControllerOpen, "SDL_GameControllerOpen");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (real_count < 0) real_count = 0;

    if (joystick_index < real_count)
        return real_SDL_GameControllerOpen ? real_SDL_GameControllerOpen(joystick_index) : nullptr;
    return reinterpret_cast<SDL_GameController*>(SDL_JoystickOpen(joystick_index));
}

EXPORT void SDL_GameControllerClose(SDL_GameController* gamecontroller) {
    if (get_fake_slot(gamecontroller) >= 0) {
        SDL_JoystickClose(reinterpret_cast<SDL_Joystick*>(gamecontroller));
        return;
    }
    resolve_sym(real_SDL_GameControllerClose, "SDL_GameControllerClose");
    if (real_SDL_GameControllerClose) real_SDL_GameControllerClose(gamecontroller);
}

EXPORT SDL_bool SDL_GameControllerGetAttached(SDL_GameController* gamecontroller) {
    if (get_fake_slot(gamecontroller) >= 0)
        return SDL_JoystickGetAttached(reinterpret_cast<SDL_Joystick*>(gamecontroller));
    resolve_sym(real_SDL_GameControllerGetAttached, "SDL_GameControllerGetAttached");
    return real_SDL_GameControllerGetAttached ? real_SDL_GameControllerGetAttached(gamecontroller) : SDL_FALSE;
}

EXPORT SDL_Joystick* SDL_GameControllerGetJoystick(SDL_GameController* gamecontroller) {
    if (get_fake_slot(gamecontroller) >= 0)
        return reinterpret_cast<SDL_Joystick*>(gamecontroller);
    resolve_sym(real_SDL_GameControllerGetJoystick, "SDL_GameControllerGetJoystick");
    return real_SDL_GameControllerGetJoystick ? real_SDL_GameControllerGetJoystick(gamecontroller) : nullptr;
}

EXPORT SDL_GameController* SDL_GameControllerFromInstanceID(SDL_JoystickID joyid) {
    if (joyid >= 1000 && joyid < 1000 + MAX_SLOTS)
        return reinterpret_cast<SDL_GameController*>(make_fake_joy(joyid - 1000));
    resolve_sym(real_SDL_GameControllerFromInstanceID, "SDL_GameControllerFromInstanceID");
    return real_SDL_GameControllerFromInstanceID ? real_SDL_GameControllerFromInstanceID(joyid) : nullptr;
}

EXPORT uint8_t SDL_GameControllerGetButton(SDL_GameController* gamecontroller, int button) {
    int slot = get_fake_slot(gamecontroller);
    if (slot >= 0) {
        std::lock_guard<std::mutex> lock(g_mutex);
        return (button >= 0 && button < 15) ? g_slots[slot].buttons[button] : 0;
    }
    resolve_sym(real_SDL_GameControllerGetButton, "SDL_GameControllerGetButton");
    return real_SDL_GameControllerGetButton ? real_SDL_GameControllerGetButton(gamecontroller, button) : 0;
}

EXPORT int16_t SDL_GameControllerGetAxis(SDL_GameController* gamecontroller, int axis) {
    int slot = get_fake_slot(gamecontroller);
    if (slot >= 0) {
        std::lock_guard<std::mutex> lock(g_mutex);
        return (axis >= 0 && axis < 6) ? g_slots[slot].axes[axis] : 0;
    }
    resolve_sym(real_SDL_GameControllerGetAxis, "SDL_GameControllerGetAxis");
    return real_SDL_GameControllerGetAxis ? real_SDL_GameControllerGetAxis(gamecontroller, axis) : 0;
}

EXPORT void SDL_GameControllerUpdate(void) {
    resolve_sym(real_SDL_GameControllerUpdate, "SDL_GameControllerUpdate");
    if (real_SDL_GameControllerUpdate) real_SDL_GameControllerUpdate();

    std::lock_guard<std::mutex> lock(g_mutex);
    update_all_slots_locked();
}

EXPORT int SDL_GameControllerRumble(SDL_GameController* gamecontroller, uint16_t low_frequency_rumble, uint16_t high_frequency_rumble, uint32_t duration_ms) {
    int slot = get_fake_slot(gamecontroller);
    if (slot >= 0) {
        send_vibration_rumble(low_frequency_rumble, high_frequency_rumble, duration_ms, static_cast<uint16_t>(slot));
        return 0;
    }
    resolve_sym(real_SDL_GameControllerRumble, "SDL_GameControllerRumble");
    return real_SDL_GameControllerRumble ? real_SDL_GameControllerRumble(gamecontroller, low_frequency_rumble, high_frequency_rumble, duration_ms) : -1;
}

EXPORT SDL_GameControllerType SDL_GameControllerGetType(SDL_GameController* gamecontroller) {
    if (get_fake_slot(gamecontroller) >= 0) return SDL_CONTROLLER_TYPE_XBOX360;
    resolve_sym(real_SDL_GameControllerGetType, "SDL_GameControllerGetType");
    return real_SDL_GameControllerGetType ? real_SDL_GameControllerGetType(gamecontroller) : SDL_CONTROLLER_TYPE_UNKNOWN;
}

EXPORT SDL_GameControllerType SDL_GameControllerTypeForIndex(int joystick_index) {
    resolve_sym(real_SDL_NumJoysticks, "SDL_NumJoysticks");
    resolve_sym(real_SDL_GameControllerTypeForIndex, "SDL_GameControllerTypeForIndex");
    int real_count = real_SDL_NumJoysticks ? real_SDL_NumJoysticks() : 0;
    if (joystick_index < real_count)
        return real_SDL_GameControllerTypeForIndex ? real_SDL_GameControllerTypeForIndex(joystick_index) : SDL_CONTROLLER_TYPE_UNKNOWN;
    return SDL_CONTROLLER_TYPE_XBOX360;
}

EXPORT SDL_GameControllerButtonBind SDL_GameControllerGetBindForButton(SDL_GameController* gamecontroller, int button) {
    if (get_fake_slot(gamecontroller) >= 0) {
        SDL_GameControllerButtonBind bind{};
        if (button >= SDL_CONTROLLER_BUTTON_A && button <= SDL_CONTROLLER_BUTTON_RIGHTSHOULDER) {
            bind.bindType = SDL_CONTROLLER_BINDTYPE_BUTTON;
            bind.value.button = button;
        } else if (button >= SDL_CONTROLLER_BUTTON_DPAD_UP && button <= SDL_CONTROLLER_BUTTON_DPAD_RIGHT) {
            bind.bindType = SDL_CONTROLLER_BINDTYPE_HAT;
            bind.value.hat.hat = 0;
            if (button == SDL_CONTROLLER_BUTTON_DPAD_UP)         bind.value.hat.hat_mask = 0x01;
            else if (button == SDL_CONTROLLER_BUTTON_DPAD_RIGHT) bind.value.hat.hat_mask = 0x02;
            else if (button == SDL_CONTROLLER_BUTTON_DPAD_DOWN)  bind.value.hat.hat_mask = 0x04;
            else if (button == SDL_CONTROLLER_BUTTON_DPAD_LEFT)  bind.value.hat.hat_mask = 0x08;
        }
        return bind;
    }
    resolve_sym(real_SDL_GameControllerGetBindForButton, "SDL_GameControllerGetBindForButton");
    return real_SDL_GameControllerGetBindForButton ? real_SDL_GameControllerGetBindForButton(gamecontroller, button) : SDL_GameControllerButtonBind{};
}

EXPORT SDL_GameControllerButtonBind SDL_GameControllerGetBindForAxis(SDL_GameController* gamecontroller, int axis) {
    if (get_fake_slot(gamecontroller) >= 0) {
        SDL_GameControllerButtonBind bind{};
        if (axis >= 0 && axis < 6) {
            bind.bindType = SDL_CONTROLLER_BINDTYPE_AXIS;
            bind.value.axis = axis;
        }
        return bind;
    }
    resolve_sym(real_SDL_GameControllerGetBindForAxis, "SDL_GameControllerGetBindForAxis");
    return real_SDL_GameControllerGetBindForAxis ? real_SDL_GameControllerGetBindForAxis(gamecontroller, axis) : SDL_GameControllerButtonBind{};
}

// ---------------------------------------------------------------
// SDL event loop API
// ---------------------------------------------------------------
EXPORT void SDL_PumpEvents(void) {
    resolve_sym(real_SDL_PumpEvents, "SDL_PumpEvents");
    if (real_SDL_PumpEvents) real_SDL_PumpEvents();

    std::lock_guard<std::mutex> lock(g_mutex);
    update_all_slots_locked();
}

EXPORT int SDL_PollEvent(SDL_Event* event) {
    resolve_sym(real_SDL_PollEvent, "SDL_PollEvent");
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        update_all_slots_locked();
        if (!g_event_queue.empty()) {
            if (event) memcpy(event, &g_event_queue.front(), sizeof(SDL_Event));
            g_event_queue.pop_front();
            return 1;
        }
    }
    return real_SDL_PollEvent ? real_SDL_PollEvent(event) : 0;
}

EXPORT int SDL_WaitEventTimeout(SDL_Event* event, int timeout_ms) {
    resolve_sym(real_SDL_WaitEventTimeout, "SDL_WaitEventTimeout");

    {
        std::lock_guard<std::mutex> lock(g_mutex);
        update_all_slots_locked();
        if (!g_event_queue.empty()) {
            if (event) memcpy(event, &g_event_queue.front(), sizeof(SDL_Event));
            g_event_queue.pop_front();
            return 1;
        }
    }

    // Delegate to real SDL with a short cap so we re-enter soon enough to
    // deliver newly arrived fake input without starving the app.
    int capped = (timeout_ms < 0 || timeout_ms > 16) ? 16 : timeout_ms;
    int r = real_SDL_WaitEventTimeout ? real_SDL_WaitEventTimeout(event, capped) : 0;
    if (r) return r;

    std::lock_guard<std::mutex> lock(g_mutex);
    update_all_slots_locked();
    if (!g_event_queue.empty()) {
        if (event) memcpy(event, &g_event_queue.front(), sizeof(SDL_Event));
        g_event_queue.pop_front();
        return 1;
    }
    return 0;
}

EXPORT int SDL_PeepEvents(SDL_Event* events, int numevents, SDL_eventaction action, uint32_t minType, uint32_t maxType) {
    resolve_sym(real_SDL_PeepEvents, "SDL_PeepEvents");

    if (action == SDL_PEEKEVENT || action == SDL_GETEVENT) {
        std::lock_guard<std::mutex> lock(g_mutex);
        update_all_slots_locked();
        if (!g_event_queue.empty() && events && numevents > 0) {
            int copied = 0;
            for (auto it = g_event_queue.begin(); it != g_event_queue.end() && copied < numevents; ) {
                if (it->type >= minType && it->type <= maxType) {
                    memcpy(&events[copied++], &*it, sizeof(SDL_Event));
                    if (action == SDL_GETEVENT) { it = g_event_queue.erase(it); continue; }
                }
                ++it;
            }
            if (copied > 0) return copied;
        }
    }
    return real_SDL_PeepEvents ? real_SDL_PeepEvents(events, numevents, action, minType, maxType) : 0;
}