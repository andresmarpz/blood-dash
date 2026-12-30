#include <jni.h>
#include <GLES2/gl2.h>
#include <android/log.h>
#include <math.h>
#include <pthread.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "core_wasm.h"

#define TAG "BloodDash"

/*
 * Mali-400 MP2 OpenGL ES 2.0 renderer consuming Blood `pkg/ui` FrameBuffers.
 *
 * All GPU instance structs match `pkg/ui/mac/ui_types.h` bit-for-bit (asserted
 * at compile time). Colors in QuadInst/StrokeInst/TriInst are linear-premultiplied
 * binary16 RGBA and unpacked + converted to straight sRGB on CPU so Mali-400
 * fragment shaders stay minimal.
 */

#define LOGICAL_W 1024.0f
#define LOGICAL_H 600.0f

#define FONT_SLOTS 3
#define FONT_RASTER_PX 48.0f
#define FONT_CELL 64.0f
#define FONT_COLS 16
#define FONT_BASELINE 50.0f
#define FONT_PAD_X 4.0f
#define GLYPH_COUNT 128

#define ICON_CELL 64.0f
#define ICON_COLS 8
#define ICON_COUNT 16

/* Flags & constants matching pkg/ui/gpu/abi.blood and pkg/ui/ui_clips.h */
#define QUAD_RECT 0u
#define QUAD_GLOW 4u
#define QUAD_GRADIENT 5u

#define FLAG_OVERLAY 4u
#define FLAG_CLIP_INDEX 32u
#define FLAG_DRAW_BAND_SHIFT 8u
#define FLAG_DRAW_BAND_MASK 0xFF00u

#define STROKE_LINE 0u
#define STROKE_BEZIER 1u
#define STROKE_ARC 2u
#define STROKE_OVERLAY 4u
#define NO_CLIP 0xFFFFFFFFu

#define RUN_TRIM_CAP 0x04u
#define RUN_BANDED 0x08u
#define RUN_CLIP_INDEX 0x40u
#define RUN_OVERLAY 0x80u

#define ICON_CLIP_INDEX 0x40u
#define ICON_OVERLAY 0x80u
#define ICON_BAND_LO_MASK 0x3Cu
#define ICON_BAND_LO_SHIFT 2u
#define ICON_BAND_HI_MASK 0xF0u

/* ---------- Exact pkg/ui GPU ABI structs ---------- */
typedef struct {
    float rect[4];
    float clip[4];
    uint32_t kind;
    uint32_t flags;
    uint16_t radii[4];
    uint16_t border[4];
    uint16_t fill[4];
    uint16_t second_ink[4];
    uint16_t shadow[4];
} QuadInst;
_Static_assert(sizeof(QuadInst) == 80, "QuadInst size");
_Static_assert(offsetof(QuadInst, fill) == 56, "QuadInst.fill offset");

typedef struct {
    float ctrl[4];
    float end_w[4];
    uint16_t arc[4];
    uint16_t ink[4];
    uint32_t meta[4];
} StrokeInst;
_Static_assert(sizeof(StrokeInst) == 64, "StrokeInst size");

typedef struct {
    float a[2];
    float b[2];
    float c[2];
    uint16_t ink_a[4];
    uint16_t ink_b[4];
    uint16_t ink_c[4];
    uint32_t meta[4];
} TriInst;
_Static_assert(sizeof(TriInst) == 64, "TriInst size");

typedef struct {
    float rect[4];
    float clip[4];
    uint32_t byte_off;
    uint32_t byte_len;
    uint16_t size_milli;
    uint8_t face;
    uint8_t align;
    uint8_t rgba[4];
    float shift[2];
    float loose;
    float fade_y;
} TextRun;
_Static_assert(sizeof(TextRun) == 64, "TextRun size");

typedef struct {
    float rect[4];
    float clip[4];
    uint32_t byte_off;
    uint32_t byte_len;
    uint16_t size_milli;
    uint8_t kind;
    uint8_t weight;
    uint8_t rgba[4];
} IconRun;
_Static_assert(sizeof(IconRun) == 48, "IconRun size");

typedef struct {
    float rect[4];
    float radii[4];
} ClipRect;
_Static_assert(sizeof(ClipRect) == 32, "ClipRect size");

typedef struct {
    float x, y, u, v;
} TexVertex;

typedef struct {
    float x, y, r, g, b, a;
} ColorVertex;

typedef struct {
    GLuint prog;
    GLint u_view;
    GLint u_rect;
    GLint u_radii;
    GLint u_color;
    GLint u_color2;
    GLint u_params;   /* x=kind, y=border_w, z=grad_vert_or_sigma, w=rim_alpha */
    GLint u_clip_rect;
    GLint u_clip_radii;
    GLint u_has_rclip;
    GLint u_dpr;
} QuadShader;

typedef struct {
    GLuint prog;
    GLint u_view;
    GLint u_clip_rect;
    GLint u_clip_radii;
    GLint u_has_rclip;
    GLint u_dpr;
} ColorShader;

typedef struct {
    GLuint prog;
    GLint u_view;
    GLint u_color;
    GLint u_tex;
} TexShader;

typedef struct {
    uint8_t* pixels;
    int w;
    int h;
    float advances[GLYPH_COUNT]; /* normalized per 1.0 pt */
    float ascent;
    float descent;
    float leading;
    float cap_height;
    int ready;
    GLuint tex;
} FontSlot;

typedef struct {
    u32 ptr;
    u32 cap_bytes;
} WasmBuf;

static w2c_blood__dash g_inst;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_wasm_ready = 0;
static u64 g_handle = 0;
static int g_width = 1024;
static int g_height = 600;
static float g_scale_x = 1.0f;
static float g_scale_y = 1.0f;
static float g_dpr = 1.0f;

static FontSlot g_fonts[FONT_SLOTS];
static uint8_t* g_icon_pixels = NULL;
static int g_icon_w = 0;
static int g_icon_h = 0;
static GLuint g_icon_tex = 0;

static int g_gl_ready = 0;
static QuadShader g_quad_sh;
static ColorShader g_color_sh;
static TexShader g_tex_sh;

/* CPU side night tint multiplier (zero extra draw calls, Mali-400 MP2 safe). */
static float g_tint_r = 1.0f;
static float g_tint_g = 1.0f;
static float g_tint_b = 1.0f;

/* Reusable Wasm scratch planes */
static WasmBuf g_wb_counts = {0, 0};
static WasmBuf g_wb_quads = {0, 0};
static WasmBuf g_wb_tris = {0, 0};
static WasmBuf g_wb_strokes = {0, 0};
static WasmBuf g_wb_runs = {0, 0};
static WasmBuf g_wb_icons = {0, 0};
static WasmBuf g_wb_clips = {0, 0};
static WasmBuf g_wb_text = {0, 0};
static WasmBuf g_wb_str = {0, 0};
static WasmBuf g_wb_str2 = {0, 0};
static WasmBuf g_wb_str3 = {0, 0};
static WasmBuf g_wb_str4 = {0, 0};
static WasmBuf g_wb_str5 = {0, 0};
static WasmBuf g_wb_adv = {0, 0};
static WasmBuf g_wb_settings = {0, 0};

/* Cached frame copies in host heap (for rendering even if Wasm memory moves) */
static QuadInst* g_quads = NULL;
static uint32_t g_quads_n = 0, g_quads_cap = 0;
static TriInst* g_tris = NULL;
static uint32_t g_tris_n = 0, g_tris_cap = 0;
static StrokeInst* g_strokes = NULL;
static uint32_t g_strokes_n = 0, g_strokes_cap = 0;
static TextRun* g_runs = NULL;
static uint32_t g_runs_n = 0, g_runs_cap = 0;
static IconRun* g_icons = NULL;
static uint32_t g_icons_n = 0, g_icons_cap = 0;
static ClipRect* g_clips = NULL;
static uint32_t g_clips_n = 0, g_clips_cap = 0;
static uint8_t* g_text = NULL;
static uint32_t g_text_n = 0, g_text_cap = 0;

/* CPU vertex scratch buffers */
static TexVertex* g_tverts = NULL;
static size_t g_tverts_cap = 0;
static ColorVertex* g_cverts = NULL;
static size_t g_cverts_cap = 0;

static void log_err(const char* msg) {
    __android_log_print(ANDROID_LOG_ERROR, TAG, "%s", msg);
}

/* ---------- Portable binary16 & linear->sRGB unpacking ---------- */
static float f16_to_f32(uint16_t h) {
    uint32_t sign = (uint32_t)(h & 0x8000u) << 16;
    uint32_t exp  = (h >> 10) & 0x1Fu;
    uint32_t mant = h & 0x03FFu;
    uint32_t bits;
    if (exp == 0u) {
        if (mant == 0u) {
            bits = sign;
        } else {
            exp = 1u;
            while ((mant & 0x0400u) == 0u) { mant <<= 1; exp--; }
            mant &= 0x03FFu;
            bits = sign | ((exp + 112u) << 23) | (mant << 13);
        }
    } else if (exp == 31u) {
        bits = sign | 0x7F800000u | (mant << 13);
    } else {
        bits = sign | ((exp + 112u) << 23) | (mant << 13);
    }
    float out;
    memcpy(&out, &bits, 4);
    return out;
}

static float lin_to_srgb_chan(float c) {
    if (c <= 0.0f) return 0.0f;
    if (c >= 1.0f) return 1.0f;
    if (c <= 0.0031308f) return c * 12.92f;
    return 1.055f * powf(c, 1.0f / 2.4f) - 0.055f;
}

static void unpack_premul_srgb(const uint16_t h[4], float out[4]) {
    float r = f16_to_f32(h[0]);
    float g = f16_to_f32(h[1]);
    float b = f16_to_f32(h[2]);
    float a = f16_to_f32(h[3]);
    if (a < 0.0f) a = 0.0f;
    if (a > 1.0f) a = 1.0f;
    if (a > 1e-5f) {
        float inv = 1.0f / a;
        out[0] = lin_to_srgb_chan(r * inv) * g_tint_r;
        out[1] = lin_to_srgb_chan(g * inv) * g_tint_g;
        out[2] = lin_to_srgb_chan(b * inv) * g_tint_b;
        out[3] = a;
    } else {
        out[0] = out[1] = out[2] = out[3] = 0.0f;
    }
}

/* ---------- Buffer helpers ---------- */
static u32 ensure_wasm_buf(WasmBuf* wb, u32 need_bytes, u32 align) {
    if (need_bytes == 0) return wb->ptr;
    if (wb->ptr != 0 && wb->cap_bytes >= need_bytes) return wb->ptr;
    if (wb->ptr != 0) {
        w2c_blood__dash_blood_free(&g_inst, wb->ptr, wb->cap_bytes);
        wb->ptr = 0;
        wb->cap_bytes = 0;
    }
    u32 cap = need_bytes < 256u ? 256u : need_bytes;
    cap = (cap + 15u) & ~15u;
    wb->ptr = w2c_blood__dash_blood_alloc(&g_inst, cap, align);
    wb->cap_bytes = wb->ptr ? cap : 0u;
    return wb->ptr;
}

static void* ensure_host_buf(void** ptr, uint32_t* cap, uint32_t need, size_t elem_size) {
    if (need <= *cap) return *ptr;
    uint32_t next = *cap ? *cap : 64u;
    while (next < need) next *= 2u;
    void* resized = realloc(*ptr, (size_t)next * elem_size);
    if (!resized) {
        log_err("host buffer realloc failed");
        return NULL;
    }
    *ptr = resized;
    *cap = next;
    return resized;
}

static void ensure_tverts(size_t count) {
    if (count <= g_tverts_cap) return;
    size_t next = g_tverts_cap ? g_tverts_cap : 1024;
    while (next < count) next *= 2;
    TexVertex* p = (TexVertex*)realloc(g_tverts, next * sizeof(TexVertex));
    if (p) { g_tverts = p; g_tverts_cap = next; }
}

static void ensure_cverts(size_t count) {
    if (count <= g_cverts_cap) return;
    size_t next = g_cverts_cap ? g_cverts_cap : 2048;
    while (next < count) next *= 2;
    ColorVertex* p = (ColorVertex*)realloc(g_cverts, next * sizeof(ColorVertex));
    if (p) { g_cverts = p; g_cverts_cap = next; }
}

/* ---------- GLES2 shader compilation ---------- */
static GLuint compile_shader(GLenum type, const char* src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, NULL);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char buf[1024];
        GLsizei len = 0;
        glGetShaderInfoLog(s, sizeof(buf), &len, buf);
        __android_log_print(ANDROID_LOG_ERROR, TAG, "shader compile failed: %.*s", (int)len, buf);
        glDeleteShader(s);
        return 0;
    }
    return s;
}

static GLuint link_program(const char* vs_src, const char* fs_src,
                           const char* a0, const char* a1) {
    GLuint vs = compile_shader(GL_VERTEX_SHADER, vs_src);
    if (!vs) return 0;
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, fs_src);
    if (!fs) { glDeleteShader(vs); return 0; }
    GLuint prog = glCreateProgram();
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    if (a0) glBindAttribLocation(prog, 0, a0);
    if (a1) glBindAttribLocation(prog, 1, a1);
    glLinkProgram(prog);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = 0;
    glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        char buf[1024];
        GLsizei len = 0;
        glGetProgramInfoLog(prog, sizeof(buf), &len, buf);
        __android_log_print(ANDROID_LOG_ERROR, TAG, "program link failed: %.*s", (int)len, buf);
        glDeleteProgram(prog);
        return 0;
    }
    return prog;
}

static GLuint make_alpha_texture(const uint8_t* pixels, int w, int h) {
    GLuint tex = 0;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_ALPHA, w, h, 0, GL_ALPHA, GL_UNSIGNED_BYTE, pixels);
    glGenerateMipmap(GL_TEXTURE_2D);
    return tex;
}

static int setup_gl(void) {
    if (g_gl_ready) return 1;

    static const char* quad_vs =
        "attribute vec2 a_pos;\n"
        "uniform vec2 u_view;\n"
        "varying vec2 v_pos;\n"
        "void main() {\n"
        "  v_pos = a_pos;\n"
        "  vec2 p = a_pos / u_view;\n"
        "  gl_Position = vec4(p.x * 2.0 - 1.0, 1.0 - p.y * 2.0, 0.0, 1.0);\n"
        "}\n";

    static const char* quad_fs =
        "precision highp float;\n"
        "varying vec2 v_pos;\n"
        "uniform vec4 u_rect;\n"
        "uniform vec4 u_radii;\n"
        "uniform vec4 u_color;\n"
        "uniform vec4 u_color2;\n"
        "uniform vec4 u_params;\n"
        "uniform vec4 u_clip_rect;\n"
        "uniform vec4 u_clip_radii;\n"
        "uniform float u_has_rclip;\n"
        "uniform float u_dpr;\n"
        "float pick_r(vec2 p, vec4 r) {\n"
        "  vec2 pair = (p.x > 0.0) ? r.yz : r.xw;\n"
        "  return max((p.y > 0.0) ? pair.y : pair.x, 0.0);\n"
        "}\n"
        "float rrect_sdf(vec2 p, vec2 hs, float r) {\n"
        "  float rad = min(r, min(hs.x, hs.y));\n"
        "  vec2 q = abs(p) - (hs - vec2(rad));\n"
        "  return length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - rad;\n"
        "}\n"
        "void main() {\n"
        "  float clip_a = 1.0;\n"
        "  if (u_has_rclip > 0.5) {\n"
        "    vec2 chs = u_clip_rect.zw * 0.5;\n"
        "    vec2 cp = v_pos - (u_clip_rect.xy + chs);\n"
        "    float cr = pick_r(cp, u_clip_radii);\n"
        "    float cd = rrect_sdf(cp, chs, cr);\n"
        "    clip_a = clamp(0.5 - cd * u_dpr, 0.0, 1.0);\n"
        "    if (clip_a <= 0.001) discard;\n"
        "  }\n"
        "  vec2 hs = u_rect.zw * 0.5;\n"
        "  vec2 p = v_pos - (u_rect.xy + hs);\n"
        "  float kind = u_params.x;\n"
        "  if (kind > 3.5 && kind < 4.5) {\n"
        "    vec2 np = p / max(hs, vec2(1.0));\n"
        "    float sig = max(u_params.z, 0.05);\n"
        "    float g = exp(-dot(np, np) / (2.0 * sig * sig));\n"
        "    gl_FragColor = vec4(u_color.rgb, u_color.a * g * clip_a);\n"
        "    return;\n"
        "  }\n"
        "  float r = pick_r(p, u_radii);\n"
        "  float d = rrect_sdf(p, hs, r);\n"
        "  float outer_a = clamp(0.5 - d * u_dpr, 0.0, 1.0);\n"
        "  if (outer_a <= 0.001) discard;\n"
        "  vec4 col = u_color;\n"
        "  if (kind > 4.5) {\n"
        "    float t = (u_params.z > 0.5)\n"
        "      ? clamp((v_pos.y - u_rect.y) / max(u_rect.w, 1.0), 0.0, 1.0)\n"
        "      : clamp((v_pos.x - u_rect.x) / max(u_rect.z, 1.0), 0.0, 1.0);\n"
        "    col = mix(u_color, u_color2, t);\n"
        "    float rim = u_params.w;\n"
        "    if (rim > 0.001 && u_params.y > 0.01) {\n"
        "      float inner_a = clamp(0.5 - (d + u_params.y) * u_dpr, 0.0, 1.0);\n"
        "      float ba = clamp(outer_a - inner_a, 0.0, 1.0) * rim;\n"
        "      col.rgb = mix(col.rgb, vec3(1.0), ba);\n"
        "    }\n"
        "    gl_FragColor = vec4(col.rgb, col.a * outer_a * clip_a);\n"
        "    return;\n"
        "  }\n"
        "  float bw = u_params.y;\n"
        "  if (bw > 0.01 && u_color2.a > 0.001) {\n"
        "    float inner_a = clamp(0.5 - (d + bw) * u_dpr, 0.0, 1.0);\n"
        "    float border_m = clamp(outer_a - inner_a, 0.0, 1.0);\n"
        "    float fa = col.a * inner_a;\n"
        "    float ba = u_color2.a * border_m;\n"
        "    float out_a = ba + fa * (1.0 - ba);\n"
        "    vec3 out_rgb = (out_a > 0.001)\n"
        "      ? (u_color2.rgb * ba + col.rgb * fa * (1.0 - ba)) / out_a\n"
        "      : vec3(0.0);\n"
        "    gl_FragColor = vec4(out_rgb, out_a * clip_a);\n"
        "    return;\n"
        "  }\n"
        "  gl_FragColor = vec4(col.rgb, col.a * outer_a * clip_a);\n"
        "}\n";

    static const char* color_vs =
        "attribute vec2 a_pos;\n"
        "attribute vec4 a_color;\n"
        "uniform vec2 u_view;\n"
        "varying vec2 v_pos;\n"
        "varying vec4 v_color;\n"
        "void main() {\n"
        "  v_pos = a_pos;\n"
        "  v_color = a_color;\n"
        "  vec2 p = a_pos / u_view;\n"
        "  gl_Position = vec4(p.x * 2.0 - 1.0, 1.0 - p.y * 2.0, 0.0, 1.0);\n"
        "}\n";

    static const char* color_fs =
        "precision highp float;\n"
        "varying vec2 v_pos;\n"
        "varying vec4 v_color;\n"
        "uniform vec4 u_clip_rect;\n"
        "uniform vec4 u_clip_radii;\n"
        "uniform float u_has_rclip;\n"
        "uniform float u_dpr;\n"
        "float pick_r(vec2 p, vec4 r) {\n"
        "  vec2 pair = (p.x > 0.0) ? r.yz : r.xw;\n"
        "  return max((p.y > 0.0) ? pair.y : pair.x, 0.0);\n"
        "}\n"
        "void main() {\n"
        "  float ca = 1.0;\n"
        "  if (u_has_rclip > 0.5) {\n"
        "    vec2 chs = u_clip_rect.zw * 0.5;\n"
        "    vec2 cp = v_pos - (u_clip_rect.xy + chs);\n"
        "    float cr = min(pick_r(cp, u_clip_radii), min(chs.x, chs.y));\n"
        "    vec2 q = abs(cp) - (chs - vec2(cr));\n"
        "    float cd = length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - cr;\n"
        "    ca = clamp(0.5 - cd * u_dpr, 0.0, 1.0);\n"
        "    if (ca <= 0.001) discard;\n"
        "  }\n"
        "  gl_FragColor = vec4(v_color.rgb, v_color.a * ca);\n"
        "}\n";

    static const char* tex_vs =
        "attribute vec2 a_pos;\n"
        "attribute vec2 a_uv;\n"
        "uniform vec2 u_view;\n"
        "varying vec2 v_uv;\n"
        "void main() {\n"
        "  v_uv = a_uv;\n"
        "  vec2 p = a_pos / u_view;\n"
        "  gl_Position = vec4(p.x * 2.0 - 1.0, 1.0 - p.y * 2.0, 0.0, 1.0);\n"
        "}\n";

    static const char* tex_fs =
        "precision mediump float;\n"
        "varying vec2 v_uv;\n"
        "uniform sampler2D u_tex;\n"
        "uniform vec4 u_color;\n"
        "void main() {\n"
        "  float a = texture2D(u_tex, v_uv).a;\n"
        "  gl_FragColor = vec4(u_color.rgb, u_color.a * a);\n"
        "}\n";

    g_quad_sh.prog = link_program(quad_vs, quad_fs, "a_pos", NULL);
    g_color_sh.prog = link_program(color_vs, color_fs, "a_pos", "a_color");
    g_tex_sh.prog = link_program(tex_vs, tex_fs, "a_pos", "a_uv");
    if (!g_quad_sh.prog || !g_color_sh.prog || !g_tex_sh.prog) {
        log_err("failed to create GLES2 shaders");
        return 0;
    }

    g_quad_sh.u_view = glGetUniformLocation(g_quad_sh.prog, "u_view");
    g_quad_sh.u_rect = glGetUniformLocation(g_quad_sh.prog, "u_rect");
    g_quad_sh.u_radii = glGetUniformLocation(g_quad_sh.prog, "u_radii");
    g_quad_sh.u_color = glGetUniformLocation(g_quad_sh.prog, "u_color");
    g_quad_sh.u_color2 = glGetUniformLocation(g_quad_sh.prog, "u_color2");
    g_quad_sh.u_params = glGetUniformLocation(g_quad_sh.prog, "u_params");
    g_quad_sh.u_clip_rect = glGetUniformLocation(g_quad_sh.prog, "u_clip_rect");
    g_quad_sh.u_clip_radii = glGetUniformLocation(g_quad_sh.prog, "u_clip_radii");
    g_quad_sh.u_has_rclip = glGetUniformLocation(g_quad_sh.prog, "u_has_rclip");
    g_quad_sh.u_dpr = glGetUniformLocation(g_quad_sh.prog, "u_dpr");

    g_color_sh.u_view = glGetUniformLocation(g_color_sh.prog, "u_view");
    g_color_sh.u_clip_rect = glGetUniformLocation(g_color_sh.prog, "u_clip_rect");
    g_color_sh.u_clip_radii = glGetUniformLocation(g_color_sh.prog, "u_clip_radii");
    g_color_sh.u_has_rclip = glGetUniformLocation(g_color_sh.prog, "u_has_rclip");
    g_color_sh.u_dpr = glGetUniformLocation(g_color_sh.prog, "u_dpr");

    g_tex_sh.u_view = glGetUniformLocation(g_tex_sh.prog, "u_view");
    g_tex_sh.u_color = glGetUniformLocation(g_tex_sh.prog, "u_color");
    g_tex_sh.u_tex = glGetUniformLocation(g_tex_sh.prog, "u_tex");

    for (int i = 0; i < FONT_SLOTS; i++) {
        if (g_fonts[i].pixels && g_fonts[i].w > 0 && g_fonts[i].h > 0) {
            g_fonts[i].tex = make_alpha_texture(g_fonts[i].pixels, g_fonts[i].w, g_fonts[i].h);
        }
    }
    if (g_icon_pixels && g_icon_w > 0 && g_icon_h > 0) {
        g_icon_tex = make_alpha_texture(g_icon_pixels, g_icon_w, g_icon_h);
    }

    g_gl_ready = 1;
    return 1;
}

/* ---------- Clipping helpers ---------- */
typedef struct {
    bool active;
    bool hidden;
    bool rounded;
    float rect[4];
    float radii[4];
} ResolvedClip;

static ResolvedClip resolve_inline_clip(const float c[4]) {
    ResolvedClip rc = {0};
    if (c[0] == 0.0f && c[1] == 0.0f && c[2] == 0.0f && c[3] == 0.0f) {
        return rc;
    }
    if (!(c[2] > 0.0f && c[3] > 0.0f)) {
        rc.hidden = true;
        return rc;
    }
    rc.active = true;
    memcpy(rc.rect, c, sizeof(rc.rect));
    return rc;
}

static ResolvedClip resolve_clip_slot(uint32_t slot) {
    ResolvedClip rc = {0};
    if (slot == NO_CLIP) return rc;
    if (slot >= g_clips_n) {
        rc.hidden = true;
        return rc;
    }
    const ClipRect* cr = &g_clips[slot];
    rc = resolve_inline_clip(cr->rect);
    if (rc.active) {
        memcpy(rc.radii, cr->radii, sizeof(rc.radii));
        float mr = fmaxf(fmaxf(rc.radii[0], rc.radii[1]), fmaxf(rc.radii[2], rc.radii[3]));
        if (mr > 0.05f) rc.rounded = true;
    }
    return rc;
}

static void apply_scissor(const ResolvedClip* rc) {
    if (!rc->active) {
        glDisable(GL_SCISSOR_TEST);
        return;
    }
    int x0 = (int)floorf(rc->rect[0] * g_scale_x);
    int y0 = (int)floorf(rc->rect[1] * g_scale_y);
    int x1 = (int)ceilf((rc->rect[0] + rc->rect[2]) * g_scale_x);
    int y1 = (int)ceilf((rc->rect[1] + rc->rect[3]) * g_scale_y);
    if (x0 < 0) x0 = 0;
    if (y0 < 0) y0 = 0;
    if (x1 > g_width) x1 = g_width;
    if (y1 > g_height) y1 = g_height;
    int sw = x1 - x0;
    int sh = y1 - y0;
    if (sw < 0) sw = 0;
    if (sh < 0) sh = 0;
    glEnable(GL_SCISSOR_TEST);
    glScissor(x0, g_height - y1, sw, sh);
}

/* ---------- QuadInst drawing ---------- */
static void draw_quad_inst(const QuadInst* q) {
    if (!(q->rect[2] > 0.0f && q->rect[3] > 0.0f)) return;
    ResolvedClip clip;
    if ((q->flags & FLAG_CLIP_INDEX) != 0u) {
        clip = resolve_clip_slot(q->flags >> 16u);
    } else {
        clip = resolve_inline_clip(q->clip);
    }
    if (clip.hidden) return;

    float col1[4], col2[4];
    unpack_premul_srgb(q->fill, col1);
    unpack_premul_srgb(q->second_ink, col2);
    if (col1[3] <= 0.001f && col2[3] <= 0.001f) return;

    float radii[4] = {
        f16_to_f32(q->radii[0]), f16_to_f32(q->radii[1]),
        f16_to_f32(q->radii[2]), f16_to_f32(q->radii[3]),
    };
    float border_w = f16_to_f32(q->border[0]);
    float sh0 = f16_to_f32(q->shadow[0]);
    float sh1 = f16_to_f32(q->shadow[1]);

    float param_z = 0.0f;
    float param_w = 0.0f;
    if (q->kind == QUAD_GLOW) {
        param_z = sh0 > 0.01f ? sh0 : 0.45f;
    } else if (q->kind == QUAD_GRADIENT) {
        param_z = sh0; /* > 0.5 means vertical */
        param_w = sh1; /* rim alpha */
    }

    float x0 = q->rect[0] - 1.0f;
    float y0 = q->rect[1] - 1.0f;
    float x1 = q->rect[0] + q->rect[2] + 1.0f;
    float y1 = q->rect[1] + q->rect[3] + 1.0f;
    float verts[12] = { x0, y0, x1, y0, x0, y1, x1, y0, x1, y1, x0, y1 };

    apply_scissor(&clip);
    glUseProgram(g_quad_sh.prog);
    glUniform2f(g_quad_sh.u_view, LOGICAL_W, LOGICAL_H);
    glUniform4fv(g_quad_sh.u_rect, 1, q->rect);
    glUniform4fv(g_quad_sh.u_radii, 1, radii);
    glUniform4fv(g_quad_sh.u_color, 1, col1);
    glUniform4fv(g_quad_sh.u_color2, 1, col2);
    glUniform4f(g_quad_sh.u_params, (float)q->kind, border_w, param_z, param_w);
    glUniform4fv(g_quad_sh.u_clip_rect, 1, clip.rect);
    glUniform4fv(g_quad_sh.u_clip_radii, 1, clip.radii);
    glUniform1f(g_quad_sh.u_has_rclip, clip.rounded ? 1.0f : 0.0f);
    glUniform1f(g_quad_sh.u_dpr, g_dpr);

    glEnableVertexAttribArray(0);
    glDisableVertexAttribArray(1);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 2 * sizeof(float), verts);
    glDrawArrays(GL_TRIANGLES, 0, 6);
    glDisableVertexAttribArray(0);
}

/* ---------- ColorVertex batching (TriInst + tessellated StrokeInst) ---------- */
static void flush_cverts(size_t n, const ResolvedClip* clip) {
    if (n == 0) return;
    apply_scissor(clip);
    glUseProgram(g_color_sh.prog);
    glUniform2f(g_color_sh.u_view, LOGICAL_W, LOGICAL_H);
    glUniform4fv(g_color_sh.u_clip_rect, 1, clip->rect);
    glUniform4fv(g_color_sh.u_clip_radii, 1, clip->radii);
    glUniform1f(g_color_sh.u_has_rclip, clip->rounded ? 1.0f : 0.0f);
    glUniform1f(g_color_sh.u_dpr, g_dpr);

    glEnableVertexAttribArray(0);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, sizeof(ColorVertex), &g_cverts[0].x);
    glVertexAttribPointer(1, 4, GL_FLOAT, GL_FALSE, sizeof(ColorVertex), &g_cverts[0].r);
    glDrawArrays(GL_TRIANGLES, 0, (GLsizei)n);
    glDisableVertexAttribArray(1);
    glDisableVertexAttribArray(0);
}

static size_t push_ctri(size_t n,
                        float x0, float y0, const float c0[4],
                        float x1, float y1, const float c1[4],
                        float x2, float y2, const float c2[4]) {
    ensure_cverts(n + 3);
    if (!g_cverts) return n;
    g_cverts[n++] = (ColorVertex){x0, y0, c0[0], c0[1], c0[2], c0[3]};
    g_cverts[n++] = (ColorVertex){x1, y1, c1[0], c1[1], c1[2], c1[3]};
    g_cverts[n++] = (ColorVertex){x2, y2, c2[0], c2[1], c2[2], c2[3]};
    return n;
}

static size_t push_cquad(size_t n,
                         float x0, float y0, const float c0[4],
                         float x1, float y1, const float c1[4],
                         float x2, float y2, const float c2[4],
                         float x3, float y3, const float c3[4]) {
    n = push_ctri(n, x0, y0, c0, x1, y1, c1, x2, y2, c2);
    n = push_ctri(n, x0, y0, c0, x2, y2, c2, x3, y3, c3);
    return n;
}

/* Draws one AA line segment with optional round caps using a core + 1px feathered fringe. */
static size_t append_aa_segment(size_t n, float x0, float y0, float x1, float y1,
                                float hw, const float col[4], bool cap0, bool cap1) {
    float dx = x1 - x0;
    float dy = y1 - y0;
    float len = sqrtf(dx * dx + dy * dy);
    if (len < 1e-4f) return n;
    float tx = dx / len, ty = dy / len;
    float nx = -ty, ny = tx;

    float aa = 0.5f / (g_dpr > 0.5f ? g_dpr : 1.0f);
    float core_hw = hw > aa ? (hw - aa) : 0.0f;
    float outer_hw = hw + aa;
    float alpha_scale = hw < aa ? (hw / aa) : 1.0f;
    float solid[4] = {col[0], col[1], col[2], col[3] * alpha_scale};
    float zero[4] = {col[0], col[1], col[2], 0.0f};

    if (core_hw > 0.01f) {
        n = push_cquad(n,
            x0 + nx * core_hw, y0 + ny * core_hw, solid,
            x1 + nx * core_hw, y1 + ny * core_hw, solid,
            x1 - nx * core_hw, y1 - ny * core_hw, solid,
            x0 - nx * core_hw, y0 - ny * core_hw, solid);
    }
    /* Left AA fringe */
    n = push_cquad(n,
        x0 + nx * core_hw,  y0 + ny * core_hw,  solid,
        x1 + nx * core_hw,  y1 + ny * core_hw,  solid,
        x1 + nx * outer_hw, y1 + ny * outer_hw, zero,
        x0 + nx * outer_hw, y0 + ny * outer_hw, zero);
    /* Right AA fringe */
    n = push_cquad(n,
        x0 - nx * core_hw,  y0 - ny * core_hw,  solid,
        x0 - nx * outer_hw, y0 - ny * outer_hw, zero,
        x1 - nx * outer_hw, y1 - ny * outer_hw, zero,
        x1 - nx * core_hw,  y1 - ny * core_hw,  solid);

    if (cap0 || cap1) {
        int segs = hw > 4.0f ? 8 : 5;
        for (int end = 0; end < 2; end++) {
            if ((end == 0 && !cap0) || (end == 1 && !cap1)) continue;
            float cx = end == 0 ? x0 : x1;
            float cy = end == 0 ? y0 : y1;
            float base_ang = atan2f(ny, nx) + (end == 0 ? 0.0f : (float)M_PI);
            for (int k = 0; k < segs; k++) {
                float a0 = base_ang + (float)M_PI * (float)k / (float)segs;
                float a1 = base_ang + (float)M_PI * (float)(k + 1) / (float)segs;
                float c0 = cosf(a0), s0 = sinf(a0);
                float c1 = cosf(a1), s1 = sinf(a1);
                if (core_hw > 0.01f) {
                    n = push_ctri(n,
                        cx, cy, solid,
                        cx + c0 * core_hw, cy + s0 * core_hw, solid,
                        cx + c1 * core_hw, cy + s1 * core_hw, solid);
                }
                n = push_cquad(n,
                    cx + c0 * core_hw,  cy + s0 * core_hw,  solid,
                    cx + c1 * core_hw,  cy + s1 * core_hw,  solid,
                    cx + c1 * outer_hw, cy + s1 * outer_hw, zero,
                    cx + c0 * outer_hw, cy + s0 * outer_hw, zero);
            }
        }
    }
    return n;
}

static void draw_tri_inst(const TriInst* t) {
    ResolvedClip clip = resolve_clip_slot(t->meta[0]);
    if (clip.hidden) return;
    float ca[4], cb[4], cc[4];
    unpack_premul_srgb(t->ink_a, ca);
    unpack_premul_srgb(t->ink_b, cb);
    unpack_premul_srgb(t->ink_c, cc);
    size_t n = push_ctri(0, t->a[0], t->a[1], ca, t->b[0], t->b[1], cb, t->c[0], t->c[1], cc);
    flush_cverts(n, &clip);
}

static void draw_stroke_inst(const StrokeInst* st) {
    ResolvedClip clip = resolve_clip_slot(st->meta[0]);
    if (clip.hidden) return;
    float col[4];
    unpack_premul_srgb(st->ink, col);
    if (col[3] <= 0.001f) return;

    float hw = st->end_w[2];
    if (hw <= 0.05f) return;
    float s0 = f16_to_f32(st->arc[0]);
    float s1 = f16_to_f32(st->arc[1]);
    if (s1 <= s0 + 1e-4f) return;
    if (s0 < 0.0f) s0 = 0.0f;
    if (s1 > 1.0f) s1 = 1.0f;

    float dash_period = f16_to_f32(st->arc[3]);
    float dash_duty = (float)(st->meta[1] & 0xFFu) / 255.0f;
    bool dashed = (dash_period > 1.0f && dash_duty > 0.01f && dash_duty < 0.99f);
    bool round_caps = (st->meta[2] & 3u) != 0u;
    uint32_t kind = st->meta[3];

    size_t n = 0;

    if (kind == STROKE_LINE) {
        float x0 = st->ctrl[0], y0 = st->ctrl[1];
        float x2 = st->end_w[0], y2 = st->end_w[1];
        float ax = x0 + (x2 - x0) * s0, ay = y0 + (y2 - y0) * s0;
        float bx = x0 + (x2 - x0) * s1, by = y0 + (y2 - y0) * s1;
        if (!dashed) {
            n = append_aa_segment(n, ax, ay, bx, by, hw, col, round_caps, round_caps);
        } else {
            float total = sqrtf((bx - ax) * (bx - ax) + (by - ay) * (by - ay));
            float on_len = dash_period * dash_duty;
            for (float d = 0.0f; d < total; d += dash_period) {
                float d1 = fminf(d + on_len, total);
                float t0 = d / total, t1 = d1 / total;
                n = append_aa_segment(n,
                    ax + (bx - ax) * t0, ay + (by - ay) * t0,
                    ax + (bx - ax) * t1, ay + (by - ay) * t1,
                    hw, col, round_caps, round_caps);
            }
        }
    } else if (kind == STROKE_BEZIER) {
        float p0x = st->ctrl[0], p0y = st->ctrl[1];
        float cx  = st->ctrl[2], cy  = st->ctrl[3];
        float p2x = st->end_w[0], p2y = st->end_w[1];
        int steps = st->end_w[3] > 240.0f ? 32 : 20;
        float dist_acc = 0.0f;
        float prev_x = 0.0f, prev_y = 0.0f;
        for (int i = 0; i <= steps; i++) {
            float t = s0 + (s1 - s0) * ((float)i / (float)steps);
            float u = 1.0f - t;
            float x = u * u * p0x + 2.0f * u * t * cx + t * t * p2x;
            float y = u * u * p0y + 2.0f * u * t * cy + t * t * p2y;
            if (i > 0) {
                float seg = sqrtf((x - prev_x) * (x - prev_x) + (y - prev_y) * (y - prev_y));
                bool draw_seg = true;
                if (dashed) {
                    float phase = fmodf(dist_acc, dash_period) / dash_period;
                    draw_seg = phase < dash_duty;
                }
                if (draw_seg) {
                    n = append_aa_segment(n, prev_x, prev_y, x, y, hw, col,
                                          round_caps && (i == 1 || dashed),
                                          round_caps && (i == steps || dashed));
                }
                dist_acc += seg;
            }
            prev_x = x;
            prev_y = y;
        }
    } else if (kind == STROKE_ARC) {
        float cx = st->ctrl[0], cy = st->ctrl[1];
        float a_start = st->ctrl[2], a_end = st->ctrl[3];
        float rad = st->end_w[0];
        if (rad > 0.5f) {
            float ang0 = a_start + (a_end - a_start) * s0;
            float ang1 = a_start + (a_end - a_start) * s1;
            int steps = (int)ceilf(fabsf(ang1 - ang0) * rad / 8.0f);
            if (steps < 8) steps = 8;
            if (steps > 64) steps = 64;
            float prev_x = cx + cosf(ang0) * rad;
            float prev_y = cy + sinf(ang0) * rad;
            for (int i = 1; i <= steps; i++) {
                float a = ang0 + (ang1 - ang0) * ((float)i / (float)steps);
                float x = cx + cosf(a) * rad;
                float y = cy + sinf(a) * rad;
                n = append_aa_segment(n, prev_x, prev_y, x, y, hw, col,
                                      round_caps && i == 1,
                                      round_caps && i == steps);
                prev_x = x;
                prev_y = y;
            }
        }
    }

    flush_cverts(n, &clip);
}

/* ---------- TextRun & IconRun drawing ---------- */
static size_t append_tquad(TexVertex* out, size_t n,
                           float x0, float y0, float x1, float y1,
                           float u0, float v0, float u1, float v1) {
    out[n++] = (TexVertex){x0, y0, u0, v0};
    out[n++] = (TexVertex){x1, y0, u1, v0};
    out[n++] = (TexVertex){x0, y1, u0, v1};
    out[n++] = (TexVertex){x1, y0, u1, v0};
    out[n++] = (TexVertex){x1, y1, u1, v1};
    out[n++] = (TexVertex){x0, y1, u0, v1};
    return n;
}

static void draw_tquads(const TexVertex* verts, size_t count, GLuint tex,
                        const float color[4], const ResolvedClip* clip) {
    if (!verts || count == 0 || !tex) return;
    apply_scissor(clip);
    glUseProgram(g_tex_sh.prog);
    glUniform2f(g_tex_sh.u_view, LOGICAL_W, LOGICAL_H);
    glUniform4fv(g_tex_sh.u_color, 1, color);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, tex);
    glUniform1i(g_tex_sh.u_tex, 0);

    glEnableVertexAttribArray(0);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, sizeof(TexVertex), &verts[0].x);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, sizeof(TexVertex), &verts[0].u);
    glDrawArrays(GL_TRIANGLES, 0, (GLsizei)count);
    glDisableVertexAttribArray(1);
    glDisableVertexAttribArray(0);
}

static int utf8_next(const uint8_t* s, int len, int* pos) {
    int i = *pos;
    if (i >= len) return -1;
    uint32_t c = s[i++];
    if (c < 0x80) { *pos = i; return (int)c; }
    int extra = 0;
    uint32_t cp = 0;
    if ((c & 0xE0) == 0xC0) { cp = c & 0x1F; extra = 1; }
    else if ((c & 0xF0) == 0xE0) { cp = c & 0x0F; extra = 2; }
    else if ((c & 0xF8) == 0xF0) { cp = c & 0x07; extra = 3; }
    else { *pos = i; return 0x3F; }
    for (int k = 0; k < extra; k++) {
        if (i >= len) { *pos = len; return 0x3F; }
        uint8_t b = s[i++];
        if ((b & 0xC0) != 0x80) { *pos = i; return 0x3F; }
        cp = (cp << 6) | (b & 0x3F);
    }
    *pos = i;
    return (int)cp;
}

static int glyph_slot(int cp) {
    if (cp >= 32 && cp <= 126) return cp - 32;
    switch (cp) {
        case 0x00B0: return 95;
        case 0x2022: return 96;
        case 0x2026: return 97;
        case 0x2014: return 98;
        case 0x2013: return 99;
        case 0x00D7: return 100;
        case 0x2019: return 101;
        case 0x201C: return 102;
        case 0x201D: return 103;
        case 0x2190: return 104;
        case 0x2192: return 105;
        case 0x2191: return 106;
        case 0x2193: return 107;
        case 0x2665: return 108;
        case 0x266A: return 109;
        case 0x2713: return 110;
        case 0x25B6: return 111;
        case 0x2212: return 112;
        case 0x00B7: return 113;
        case 0x00B1: return 114;
        case 0x00E1: return 115;
        case 0x00E9: return 116;
        case 0x00ED: return 117;
        case 0x00F3: return 118;
        case 0x00FA: return 119;
        case 0x00F1: return 120;
        case 0x00C1: return 121;
        case 0x00C9: return 122;
        case 0x00CD: return 123;
        case 0x00D3: return 124;
        case 0x00DA: return 125;
        case 0x00D1: return 126;
        case 0x00FC: return 127;
        default: return 31;
    }
}

static int face_slot_for(uint8_t face) {
    if (face == 4u || face == 6u) return 2; /* MONO / TABULAR_MONO */
    if (face == 2u || face == 3u) return 1; /* SEMIBOLD / BOLD */
    return 0;                               /* MEDIUM / REGULAR */
}

static float decode_letter_spacing(const TextRun* tr, float size_pt) {
    if ((tr->align & (RUN_BANDED | RUN_CLIP_INDEX)) != (RUN_BANDED | RUN_CLIP_INDEX)) return 0.0f;
    uint32_t lane1 = 0u;
    memcpy(&lane1, &tr->clip[1], 4);
    uint32_t feat = (lane1 >> 8u) & 0x7FFu;
    uint32_t mag = feat & 0x1FFu;
    if (mag == 0u) return 0.0f;
    float units = mag > 256u ? (256.0f + (float)(mag - 256u) * 3.0f) : (float)mag;
    float em = units / 4096.0f;
    if ((feat & 1024u) != 0u) em = -em;
    return em * size_pt;
}

static void draw_text_run(const TextRun* tr) {
    if (!g_text || tr->byte_len == 0 || tr->size_milli == 0) return;
    if ((uint64_t)tr->byte_off + (uint64_t)tr->byte_len > (uint64_t)g_text_n) return;

    int fslot = face_slot_for(tr->face);
    if (!g_fonts[fslot].tex) fslot = 0;
    FontSlot* fs = &g_fonts[fslot];
    if (!fs->tex) return;

    ResolvedClip clip;
    if ((tr->align & RUN_CLIP_INDEX) != 0u) {
        uint32_t slot = NO_CLIP;
        memcpy(&slot, &tr->clip[0], 4);
        clip = resolve_clip_slot(slot);
    } else {
        clip = resolve_inline_clip(tr->clip);
    }
    if (clip.hidden) return;

    float atlas_scale = (float)fs->w / 1024.0f;
    if (atlas_scale < 0.5f) atlas_scale = 1.0f;
    float font_cell = FONT_CELL * atlas_scale;
    float font_raster = FONT_RASTER_PX * atlas_scale;
    float font_baseline = FONT_BASELINE * atlas_scale;
    float font_pad_x = FONT_PAD_X * atlas_scale;

    float size_pt = (float)tr->size_milli / 64.0f;
    float scale = size_pt / font_raster;
    float ls = decode_letter_spacing(tr, size_pt);

    const uint8_t* bytes = g_text + tr->byte_off;
    int blen = (int)tr->byte_len;

    /* Measure total line width for alignment */
    float total_w = 0.0f;
    int pos = 0;
    while (pos < blen) {
        int cp = utf8_next(bytes, blen, &pos);
        if (cp < 0) break;
        if (cp == 10 || cp == 13) continue;
        int g = glyph_slot(cp);
        float adv = fs->advances[g] * size_pt + ls;
        if (adv > 0.0f) total_w += adv;
    }

    float rx = tr->rect[0] + tr->shift[0];
    float ry = tr->rect[1] + tr->shift[1];
    float rw = tr->rect[2];
    float rh = tr->rect[3];

    uint8_t halign = tr->align & 3u;
    float pen_x = rx;
    if (halign == 1u && total_w < rw) pen_x = rx + (rw - total_w) * 0.5f;
    else if (halign == 2u && total_w < rw) pen_x = rx + (rw - total_w);

    float asc_px = fs->ascent * size_pt;
    float desc_px = fs->descent * size_pt;
    float cap_px = fs->cap_height * size_pt;
    float baseline;
    if ((tr->align & RUN_TRIM_CAP) != 0u && cap_px > 0.0f) {
        baseline = ry + (rh + cap_px) * 0.5f;
    } else {
        baseline = ry + (rh + asc_px - desc_px) * 0.5f;
    }

    float cell_px = font_cell * scale;
    float top = baseline - font_baseline * scale;
    float glyph_pad = font_pad_x * scale;
    float cell_u = font_cell / (float)fs->w;
    float cell_v = font_cell / (float)fs->h;

    ensure_tverts((size_t)blen * 6);
    if (!g_tverts) return;
    size_t n = 0;
    pos = 0;
    while (pos < blen) {
        int cp = utf8_next(bytes, blen, &pos);
        if (cp < 0) break;
        if (cp == 10 || cp == 13) continue;
        int g = glyph_slot(cp);
        int col = g % FONT_COLS;
        int row = g / FONT_COLS;
        float u0 = col * cell_u;
        float v0 = row * cell_v;
        float x0 = pen_x - glyph_pad;
        n = append_tquad(g_tverts, n, x0, top, x0 + cell_px, top + cell_px,
                         u0, v0, u0 + cell_u, v0 + cell_v);
        float adv = fs->advances[g] * size_pt + ls;
        if (adv > 0.0f) pen_x += adv;
    }

    float color[4] = {
        (tr->rgba[0] / 255.0f) * g_tint_r,
        (tr->rgba[1] / 255.0f) * g_tint_g,
        (tr->rgba[2] / 255.0f) * g_tint_b,
        tr->rgba[3] / 255.0f,
    };
    draw_tquads(g_tverts, n, fs->tex, color, &clip);
}

static int lookup_icon_id(const uint8_t* name, uint32_t len) {
    static const char* kNames[ICON_COUNT] = {
        "wifi",
        "bluetooth",
        "moon",
        "square.grid.2x2",
        "gearshape",
        "power",
        "play.fill",
        "pause.fill",
        "backward.end.fill",
        "forward.end.fill",
        "speaker.wave.2.fill",
        "speaker.slash.fill",
        "arrow.right",
        "chevron.left",
        "chevron.right",
        "location.north.fill",
    };
    for (int i = 0; i < ICON_COUNT; i++) {
        if (strlen(kNames[i]) == len && memcmp(kNames[i], name, len) == 0) {
            return i + 1;
        }
    }
    return 0;
}

static void draw_icon_run(const IconRun* ic) {
    if (!g_icon_tex || !g_text || ic->byte_len == 0) return;
    if ((uint64_t)ic->byte_off + (uint64_t)ic->byte_len > (uint64_t)g_text_n) return;

    int id = lookup_icon_id(g_text + ic->byte_off, ic->byte_len);
    if (id <= 0) return;

    ResolvedClip clip;
    if ((ic->kind & ICON_CLIP_INDEX) != 0u) {
        uint32_t slot = NO_CLIP;
        memcpy(&slot, &ic->clip[0], 4);
        clip = resolve_clip_slot(slot);
    } else {
        clip = resolve_inline_clip(ic->clip);
    }
    if (clip.hidden) return;

    float size = ic->size_milli > 0 ? ((float)ic->size_milli / 64.0f) : fminf(ic->rect[2], ic->rect[3]);
    float x0 = ic->rect[0] + (ic->rect[2] - size) * 0.5f;
    float y0 = ic->rect[1] + (ic->rect[3] - size) * 0.5f;

    int idx = id - 1;
    int col = idx % ICON_COLS;
    int row = idx / ICON_COLS;
    float cell_u = ICON_CELL / (float)g_icon_w;
    float cell_v = ICON_CELL / (float)g_icon_h;
    float u0 = col * cell_u;
    float v0 = row * cell_v;

    ensure_tverts(6);
    if (!g_tverts) return;
    size_t n = append_tquad(g_tverts, 0, x0, y0, x0 + size, y0 + size,
                            u0, v0, u0 + cell_u, v0 + cell_v);
    float color[4] = {
        (ic->rgba[0] / 255.0f) * g_tint_r,
        (ic->rgba[1] / 255.0f) * g_tint_g,
        (ic->rgba[2] / 255.0f) * g_tint_b,
        ic->rgba[3] / 255.0f,
    };
    draw_tquads(g_tverts, n, g_icon_tex, color, &clip);
}

/* ---------- Banded layer rendering ---------- */
static uint32_t quad_band(const QuadInst* q) { return (q->flags >> FLAG_DRAW_BAND_SHIFT) & 0xFFu; }
static uint32_t tri_band(const TriInst* t) { return (t->meta[1] >> 8u) & 0xFFu; }
static uint32_t stroke_band(const StrokeInst* s) { return (s->meta[2] >> 8u) & 0xFFu; }
static uint32_t icon_band(const IconRun* ic) {
    return (uint32_t)(ic->weight & ICON_BAND_HI_MASK)
         | (((uint32_t)(ic->kind & ICON_BAND_LO_MASK)) >> ICON_BAND_LO_SHIFT);
}
static uint32_t run_band(const TextRun* tr) {
    if ((tr->align & (RUN_BANDED | RUN_CLIP_INDEX)) != (RUN_BANDED | RUN_CLIP_INDEX)) return 0u;
    uint32_t lane1 = 0u;
    memcpy(&lane1, &tr->clip[1], 4);
    return lane1 & 0xFFu;
}

static void render_layer(bool overlay) {
    uint32_t max_b = 0;
    for (uint32_t i = 0; i < g_quads_n; i++) {
        if (((g_quads[i].flags & FLAG_OVERLAY) != 0u) == overlay) {
            uint32_t b = quad_band(&g_quads[i]);
            if (b > max_b) max_b = b;
        }
    }
    for (uint32_t i = 0; i < g_strokes_n; i++) {
        if (((g_strokes[i].meta[2] & STROKE_OVERLAY) != 0u) == overlay) {
            uint32_t b = stroke_band(&g_strokes[i]);
            if (b > max_b) max_b = b;
        }
    }
    for (uint32_t i = 0; i < g_runs_n; i++) {
        if (((g_runs[i].align & RUN_OVERLAY) != 0u) == overlay) {
            uint32_t b = run_band(&g_runs[i]);
            if (b > max_b) max_b = b;
        }
    }

    for (uint32_t b = 0; b <= max_b; b++) {
        for (uint32_t i = 0; i < g_quads_n; i++) {
            if (((g_quads[i].flags & FLAG_OVERLAY) != 0u) == overlay && quad_band(&g_quads[i]) == b) {
                draw_quad_inst(&g_quads[i]);
            }
        }
        for (uint32_t i = 0; i < g_tris_n; i++) {
            if (((g_tris[i].meta[1] & FLAG_OVERLAY) != 0u) == overlay && tri_band(&g_tris[i]) == b) {
                draw_tri_inst(&g_tris[i]);
            }
        }
        for (uint32_t i = 0; i < g_strokes_n; i++) {
            if (((g_strokes[i].meta[2] & STROKE_OVERLAY) != 0u) == overlay && stroke_band(&g_strokes[i]) == b) {
                draw_stroke_inst(&g_strokes[i]);
            }
        }
        for (uint32_t i = 0; i < g_icons_n; i++) {
            if (((g_icons[i].kind & ICON_OVERLAY) != 0u) == overlay && icon_band(&g_icons[i]) == b) {
                draw_icon_run(&g_icons[i]);
            }
        }
        for (uint32_t i = 0; i < g_runs_n; i++) {
            if (((g_runs[i].align & RUN_OVERLAY) != 0u) == overlay && run_band(&g_runs[i]) == b) {
                draw_text_run(&g_runs[i]);
            }
        }
    }
    glDisable(GL_SCISSOR_TEST);
}

static void pull_frame_buffers(void) {
    u32 cptr = ensure_wasm_buf(&g_wb_counts, 32u, 4u);
    if (!cptr) return;
    w2c_blood__dash_dash_frame_counts(&g_inst, g_handle, (u64)cptr);

    wasm_rt_memory_t* mem = w2c_blood__dash_memory(&g_inst);
    if (!mem || !mem->data) return;

    uint32_t counts[8];
    memcpy(counts, mem->data + cptr, sizeof(counts));
    g_quads_n   = counts[0];
    g_tris_n    = counts[1];
    g_strokes_n = counts[2];
    g_runs_n    = counts[3];
    g_icons_n   = counts[4];
    g_clips_n   = counts[6];
    g_text_n    = counts[7];

    if (g_quads_n > 0) {
        u32 p = ensure_wasm_buf(&g_wb_quads, g_quads_n * (u32)sizeof(QuadInst), 16u);
        u32 n = w2c_blood__dash_dash_copy_quads(&g_inst, g_handle, (u64)p, g_quads_n);
        mem = w2c_blood__dash_memory(&g_inst);
        if (ensure_host_buf((void**)&g_quads, &g_quads_cap, n, sizeof(QuadInst))) {
            memcpy(g_quads, mem->data + p, (size_t)n * sizeof(QuadInst));
            g_quads_n = n;
        }
    }
    if (g_tris_n > 0) {
        u32 p = ensure_wasm_buf(&g_wb_tris, g_tris_n * (u32)sizeof(TriInst), 16u);
        u32 n = w2c_blood__dash_dash_copy_tris(&g_inst, g_handle, (u64)p, g_tris_n);
        mem = w2c_blood__dash_memory(&g_inst);
        if (ensure_host_buf((void**)&g_tris, &g_tris_cap, n, sizeof(TriInst))) {
            memcpy(g_tris, mem->data + p, (size_t)n * sizeof(TriInst));
            g_tris_n = n;
        }
    }
    if (g_strokes_n > 0) {
        u32 p = ensure_wasm_buf(&g_wb_strokes, g_strokes_n * (u32)sizeof(StrokeInst), 16u);
        u32 n = w2c_blood__dash_dash_copy_strokes(&g_inst, g_handle, (u64)p, g_strokes_n);
        mem = w2c_blood__dash_memory(&g_inst);
        if (ensure_host_buf((void**)&g_strokes, &g_strokes_cap, n, sizeof(StrokeInst))) {
            memcpy(g_strokes, mem->data + p, (size_t)n * sizeof(StrokeInst));
            g_strokes_n = n;
        }
    }
    if (g_runs_n > 0) {
        u32 p = ensure_wasm_buf(&g_wb_runs, g_runs_n * (u32)sizeof(TextRun), 16u);
        u32 n = w2c_blood__dash_dash_copy_runs(&g_inst, g_handle, (u64)p, g_runs_n);
        mem = w2c_blood__dash_memory(&g_inst);
        if (ensure_host_buf((void**)&g_runs, &g_runs_cap, n, sizeof(TextRun))) {
            memcpy(g_runs, mem->data + p, (size_t)n * sizeof(TextRun));
            g_runs_n = n;
        }
    }
    if (g_icons_n > 0) {
        u32 p = ensure_wasm_buf(&g_wb_icons, g_icons_n * (u32)sizeof(IconRun), 16u);
        u32 n = w2c_blood__dash_dash_copy_icons(&g_inst, g_handle, (u64)p, g_icons_n);
        mem = w2c_blood__dash_memory(&g_inst);
        if (ensure_host_buf((void**)&g_icons, &g_icons_cap, n, sizeof(IconRun))) {
            memcpy(g_icons, mem->data + p, (size_t)n * sizeof(IconRun));
            g_icons_n = n;
        }
    }
    if (g_clips_n > 0) {
        u32 p = ensure_wasm_buf(&g_wb_clips, g_clips_n * (u32)sizeof(ClipRect), 16u);
        u32 n = w2c_blood__dash_dash_copy_clips(&g_inst, g_handle, (u64)p, g_clips_n);
        mem = w2c_blood__dash_memory(&g_inst);
        if (ensure_host_buf((void**)&g_clips, &g_clips_cap, n, sizeof(ClipRect))) {
            memcpy(g_clips, mem->data + p, (size_t)n * sizeof(ClipRect));
            g_clips_n = n;
        }
    }
    if (g_text_n > 0) {
        u32 p = ensure_wasm_buf(&g_wb_text, g_text_n, 4u);
        u32 n = w2c_blood__dash_dash_copy_text(&g_inst, g_handle, (u64)p, g_text_n);
        mem = w2c_blood__dash_memory(&g_inst);
        if (ensure_host_buf((void**)&g_text, &g_text_cap, n, 1u)) {
            memcpy(g_text, mem->data + p, (size_t)n);
            g_text_n = n;
        }
    }
}

static int blood_tint_mode(void) {
    if (!g_wasm_ready || !g_handle) return 0;
    return (int)w2c_blood__dash_dash_get_tint_mode(&g_inst, g_handle);
}

static void refresh_tint_from_blood(void) {
    int mode = blood_tint_mode();
    if (mode == 1) {
        /* Warm 2700K */
        g_tint_r = 1.0f;
        g_tint_g = 0.86f;
        g_tint_b = 0.68f;
    } else if (mode == 2) {
        /* Cockpit Red */
        g_tint_r = 1.0f;
        g_tint_g = 0.42f;
        g_tint_b = 0.34f;
    } else {
        g_tint_r = 1.0f;
        g_tint_g = 1.0f;
        g_tint_b = 1.0f;
    }
}

static void render_scene(void) {
    refresh_tint_from_blood();
    glViewport(0, 0, g_width, g_height);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_SCISSOR_TEST);
    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    glClearColor(0x12 / 255.0f, 0x12 / 255.0f, 0x12 / 255.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);

    render_layer(false);
    render_layer(true);
}

static void upload_font_metrics_to_blood(int slot) {
    if (!g_wasm_ready || !g_handle || !g_fonts[slot].ready) return;
    u32 ptr = ensure_wasm_buf(&g_wb_adv, GLYPH_COUNT * (u32)sizeof(float), 4u);
    if (!ptr) return;
    wasm_rt_memory_t* mem = w2c_blood__dash_memory(&g_inst);
    if (!mem || !mem->data) return;
    memcpy(mem->data + ptr, g_fonts[slot].advances, GLYPH_COUNT * sizeof(float));
    w2c_blood__dash_dash_set_font_metrics(
        &g_inst, g_handle, (u32)slot,
        g_fonts[slot].ascent, g_fonts[slot].descent,
        g_fonts[slot].leading, g_fonts[slot].cap_height,
        (u64)ptr, GLYPH_COUNT);
}

static void wipe_bytes(void* ptr, size_t len) {
    if (!ptr || len == 0) return;
    volatile uint8_t* vp = (volatile uint8_t*)ptr;
    while (len > 0) {
        *vp++ = 0;
        len--;
    }
}

/* Encodes UTF-16 to standard UTF-8 (surrogate pairs -> 4 bytes, lone surrogates -> U+FFFD),
   stopping before any multi-byte sequence that would cross max_len. */
static size_t encode_utf16_to_utf8(const jchar* chars, jsize len, uint8_t* out, size_t max_len) {
    size_t o = 0;
    jsize i = 0;
    while (i < len && chars && out) {
        uint32_t cp = (uint32_t)chars[i++];
        if (cp >= 0xD800u && cp <= 0xDBFFu) {
            if (i < len) {
                uint32_t lo = (uint32_t)chars[i];
                if (lo >= 0xDC00u && lo <= 0xDFFFu) {
                    i++;
                    cp = 0x10000u + ((cp - 0xD800u) << 10) + (lo - 0xDC00u);
                } else {
                    cp = 0xFFFDu;
                }
            } else {
                cp = 0xFFFDu;
            }
        } else if (cp >= 0xDC00u && cp <= 0xDFFFu) {
            cp = 0xFFFDu;
        }
        uint8_t tmp[4];
        size_t n = 0;
        if (cp < 0x80u) {
            tmp[0] = (uint8_t)cp;
            n = 1;
        } else if (cp < 0x800u) {
            tmp[0] = (uint8_t)(0xC0u | (cp >> 6));
            tmp[1] = (uint8_t)(0x80u | (cp & 0x3Fu));
            n = 2;
        } else if (cp < 0x10000u) {
            tmp[0] = (uint8_t)(0xE0u | (cp >> 12));
            tmp[1] = (uint8_t)(0x80u | ((cp >> 6) & 0x3Fu));
            tmp[2] = (uint8_t)(0x80u | (cp & 0x3Fu));
            n = 3;
        } else {
            tmp[0] = (uint8_t)(0xF0u | (cp >> 18));
            tmp[1] = (uint8_t)(0x80u | ((cp >> 12) & 0x3Fu));
            tmp[2] = (uint8_t)(0x80u | ((cp >> 6) & 0x3Fu));
            tmp[3] = (uint8_t)(0x80u | (cp & 0x3Fu));
            n = 4;
        }
        if (o + n > max_len) break;
        memcpy(out + o, tmp, n);
        o += n;
    }
    return o;
}

static size_t jstring_to_utf8_bounded(JNIEnv* env, jstring value, uint8_t* out, size_t max_len) {
    if (!env || !value || !out || max_len == 0) return 0;
    const jchar* chars = (*env)->GetStringChars(env, value, NULL);
    if (!chars) return 0;
    jsize len = (*env)->GetStringLength(env, value);
    size_t n = encode_utf16_to_utf8(chars, len, out, max_len);
    (*env)->ReleaseStringChars(env, value, chars);
    return n;
}

static void push_jstring_slot(JNIEnv* env, int slot, jstring value) {
    if (!g_wasm_ready || !g_handle) return;
    if (!value) {
        w2c_blood__dash_dash_set_string(&g_inst, g_handle, (u32)slot, 0u, 0u);
        return;
    }
    size_t max_len = 256u;
    if (slot == 15 || slot == 20 || slot == 39) max_len = 1024u;
    else if (slot == 26) max_len = 2048u;
    u32 ptr = ensure_wasm_buf(&g_wb_str, (u32)max_len, 4u);
    wasm_rt_memory_t* mem = w2c_blood__dash_memory(&g_inst);
    if (!ptr || !mem || !mem->data) return;
    size_t len = jstring_to_utf8_bounded(env, value, mem->data + ptr, max_len);
    if (len > 0) {
        w2c_blood__dash_dash_set_string(&g_inst, g_handle, (u32)slot, (u64)ptr, (u32)len);
    } else {
        w2c_blood__dash_dash_set_string(&g_inst, g_handle, (u32)slot, 0u, 0u);
    }
}

/* ---------- JNI Exports ---------- */
JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeGLContextCreated(JNIEnv* env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    g_gl_ready = 0;
    for (int i = 0; i < FONT_SLOTS; i++) g_fonts[i].tex = 0;
    g_icon_tex = 0;
    g_quad_sh.prog = 0;
    g_color_sh.prog = 0;
    g_tex_sh.prog = 0;
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetFontAtlas(
        JNIEnv* env, jobject thiz,
        jint faceSlot, jbyteArray pixels, jint w, jint h,
        jfloatArray advances, jfloat ascent, jfloat descent,
        jfloat leading, jfloat capHeight) {
    (void)thiz;
    if (faceSlot < 0 || faceSlot >= FONT_SLOTS || !pixels || w <= 0 || h <= 0) return;

    pthread_mutex_lock(&g_lock);
    FontSlot* fs = &g_fonts[faceSlot];
    size_t need = (size_t)w * (size_t)h;
    uint8_t* copy = (uint8_t*)malloc(need);
    if (copy) {
        (*env)->GetByteArrayRegion(env, pixels, 0, (jsize)need, (jbyte*)copy);
        free(fs->pixels);
        fs->pixels = copy;
        fs->w = (int)w;
        fs->h = (int)h;
    }
    if (advances) {
        jsize n = (*env)->GetArrayLength(env, advances);
        if (n > GLYPH_COUNT) n = GLYPH_COUNT;
        (*env)->GetFloatArrayRegion(env, advances, 0, n, fs->advances);
    }
    fs->ascent = ascent;
    fs->descent = descent;
    fs->leading = leading;
    fs->cap_height = capHeight;
    fs->ready = 1;
    fs->tex = 0;
    g_gl_ready = 0;
    upload_font_metrics_to_blood(faceSlot);
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetIconAtlas(
        JNIEnv* env, jobject thiz, jbyteArray pixels, jint w, jint h) {
    (void)thiz;
    if (!pixels || w <= 0 || h <= 0) return;
    pthread_mutex_lock(&g_lock);
    size_t need = (size_t)w * (size_t)h;
    uint8_t* copy = (uint8_t*)malloc(need);
    if (copy) {
        (*env)->GetByteArrayRegion(env, pixels, 0, (jsize)need, (jbyte*)copy);
        free(g_icon_pixels);
        g_icon_pixels = copy;
        g_icon_w = (int)w;
        g_icon_h = (int)h;
        g_icon_tex = 0;
        g_gl_ready = 0;
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeInit(
        JNIEnv* env, jobject thiz, jint width, jint height) {
    (void)env; (void)thiz;
    if (width <= 0 || height <= 0) return;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready) {
        wasm_rt_init();
        wasm2c_blood__dash_instantiate(&g_inst);
        w2c_blood__dash_0x5F_wasm_call_ctors(&g_inst);
        g_wasm_ready = 1;
    }
    g_width = (int)width;
    g_height = (int)height;
    g_scale_x = (float)g_width / LOGICAL_W;
    g_scale_y = (float)g_height / LOGICAL_H;
    g_dpr = 0.5f * (g_scale_x + g_scale_y);
    if (g_dpr < 0.5f) g_dpr = 1.0f;
    if (!g_handle) {
        g_handle = w2c_blood__dash_dash_init(&g_inst, (u32)LOGICAL_W, (u32)LOGICAL_H);
    }
    for (int i = 0; i < FONT_SLOTS; i++) {
        upload_font_metrics_to_blood(i);
    }
    g_gl_ready = 0;
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jint JNICALL
Java_org_blooddash_car_DashActivity_nativeTouch(
        JNIEnv* env, jobject thiz, jint kind, jfloat x, jfloat y) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    float lx = (float)x / (g_scale_x > 0.01f ? g_scale_x : 1.0f);
    float ly = (float)y / (g_scale_y > 0.01f ? g_scale_y : 1.0f);
    u32 pending = w2c_blood__dash_dash_touch(&g_inst, g_handle, (u32)kind, (f32)lx, (f32)ly);
    pthread_mutex_unlock(&g_lock);
    return (jint)pending;
}

JNIEXPORT jint JNICALL
Java_org_blooddash_car_DashActivity_nativePopAction(JNIEnv* env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    u32 code = w2c_blood__dash_dash_pop_action(&g_inst, g_handle);
    pthread_mutex_unlock(&g_lock);
    return (jint)code;
}

static jstring utf8_payload_to_jstring(JNIEnv* env, const uint8_t* bytes, size_t len) {
    if (!env) return NULL;
    if (len == 0 || !bytes) {
        jchar empty = 0;
        return (*env)->NewString(env, &empty, 0);
    }
    jchar* out = (jchar*)malloc(len * sizeof(jchar));
    if (!out) return NULL;
    size_t i = 0;
    size_t n = 0;
    while (i < len) {
        uint32_t cp = 0xFFFDu;
        uint8_t b0 = bytes[i];
        if (b0 < 0x80u) {
            cp = (uint32_t)b0;
            i += 1u;
        } else if ((b0 & 0xE0u) == 0xC0u && i + 1u < len) {
            uint8_t b1 = bytes[i + 1u];
            if ((b1 & 0xC0u) != 0x80u) {
                i += 1u;
            } else {
                uint32_t v = ((uint32_t)(b0 & 0x1Fu) << 6u) | (uint32_t)(b1 & 0x3Fu);
                if (v >= 0x80u) cp = v;
                i += 2u;
            }
        } else if ((b0 & 0xF0u) == 0xE0u && i + 2u < len) {
            uint8_t b1 = bytes[i + 1u];
            uint8_t b2 = bytes[i + 2u];
            if ((b1 & 0xC0u) != 0x80u || (b2 & 0xC0u) != 0x80u) {
                i += 1u;
            } else {
                uint32_t v = ((uint32_t)(b0 & 0x0Fu) << 12u)
                    | ((uint32_t)(b1 & 0x3Fu) << 6u)
                    | (uint32_t)(b2 & 0x3Fu);
                if (v >= 0x800u && !(v >= 0xD800u && v <= 0xDFFFu)) cp = v;
                i += 3u;
            }
        } else if ((b0 & 0xF8u) == 0xF0u && i + 3u < len) {
            uint8_t b1 = bytes[i + 1u];
            uint8_t b2 = bytes[i + 2u];
            uint8_t b3 = bytes[i + 3u];
            if ((b1 & 0xC0u) != 0x80u || (b2 & 0xC0u) != 0x80u || (b3 & 0xC0u) != 0x80u) {
                i += 1u;
            } else {
                uint32_t v = ((uint32_t)(b0 & 0x07u) << 18u)
                    | ((uint32_t)(b1 & 0x3Fu) << 12u)
                    | ((uint32_t)(b2 & 0x3Fu) << 6u)
                    | (uint32_t)(b3 & 0x3Fu);
                if (v >= 0x10000u && v <= 0x10FFFFu) cp = v;
                i += 4u;
            }
        } else {
            i += 1u;
        }
        if (cp <= 0xFFFFu) {
            out[n++] = (jchar)cp;
        } else {
            uint32_t u = cp - 0x10000u;
            out[n++] = (jchar)(0xD800u + (u >> 10u));
            out[n++] = (jchar)(0xDC00u + (u & 0x3FFu));
        }
    }
    jstring result = (*env)->NewString(env, out, (jsize)n);
    wipe_bytes(out, len * sizeof(jchar));
    free(out);
    return result;
}

JNIEXPORT jstring JNICALL
Java_org_blooddash_car_DashActivity_nativePopCommand(JNIEnv* env, jclass clazz, jintArray outCmdId) {
    (void)clazz;
    if (!env) return NULL;
    jstring result = NULL;
    int alloc_failed = 0;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return NULL;
    }
    u32 cmd_id = w2c_blood__dash_dash_pop_command(&g_inst, g_handle);
    if (cmd_id == 0u) {
        w2c_blood__dash_dash_clear_command_payload(&g_inst, g_handle);
        pthread_mutex_unlock(&g_lock);
        return NULL;
    }
    u32 ptr = w2c_blood__dash_dash_command_payload_ptr(&g_inst, g_handle);
    u32 len = w2c_blood__dash_dash_command_payload_len(&g_inst, g_handle);
    wasm_rt_memory_t* mem = w2c_blood__dash_memory(&g_inst);
    uint8_t* copy = NULL;
    size_t copy_len = 0;
    if (len > 0u) {
        size_t requested = (size_t)len;
        if (ptr != 0u && mem && mem->data && ((u64)ptr + (u64)len) <= (u64)mem->size) {
            copy = (uint8_t*)malloc(requested);
            if (copy) {
                memcpy(copy, mem->data + ptr, requested);
                copy_len = requested;
            } else {
                alloc_failed = 1;
            }
        } else {
            alloc_failed = 1;
        }
    }
    w2c_blood__dash_dash_clear_command_payload(&g_inst, g_handle);
    pthread_mutex_unlock(&g_lock);

    if (alloc_failed) {
        return NULL;
    }
    if (outCmdId && (*env)->GetArrayLength(env, outCmdId) >= 1) {
        jint id = (jint)cmd_id;
        (*env)->SetIntArrayRegion(env, outCmdId, 0, 1, &id);
    }
    result = utf8_payload_to_jstring(env, copy, copy_len);
    if (copy) {
        wipe_bytes(copy, copy_len);
        free(copy);
    }
    return result;
}

JNIEXPORT jint JNICALL
Java_org_blooddash_car_DashActivity_nativeWakeScreen(JNIEnv* env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    u32 woke = w2c_blood__dash_dash_wake_screen(&g_inst, g_handle);
    pthread_mutex_unlock(&g_lock);
    return (jint)woke;
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetScreenOff(
        JNIEnv* env, jobject thiz, jboolean off) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_screen_off(&g_inst, g_handle, off ? 1u : 0u);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetBrightness(
        JNIEnv* env, jobject thiz, jint pct) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_brightness(&g_inst, g_handle, (u32)pct);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetReverseActive(
        JNIEnv* env, jobject thiz, jboolean active) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_reverse_active(&g_inst, g_handle, active ? 1u : 0u);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jint JNICALL
Java_org_blooddash_car_DashActivity_nativeNavBack(JNIEnv* env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    u32 handled = w2c_blood__dash_dash_nav_back(&g_inst, g_handle);
    pthread_mutex_unlock(&g_lock);
    return (jint)handled;
}

JNIEXPORT jint JNICALL
Java_org_blooddash_car_DashActivity_nativeOnHomeResume(JNIEnv* env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    u32 changed = w2c_blood__dash_dash_on_home_resume(&g_inst, g_handle);
    pthread_mutex_unlock(&g_lock);
    return (jint)changed;
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetSettings(
        JNIEnv* env, jobject thiz, jintArray values) {
    (void)thiz;
    if (!values) return;
    jsize n = (*env)->GetArrayLength(env, values);
    if (n <= 0) return;
    if (n > 64) n = 64;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    u32 bytes = (u32)n * (u32)sizeof(int32_t);
    u32 ptr = ensure_wasm_buf(&g_wb_settings, bytes, 4u);
    wasm_rt_memory_t* mem = w2c_blood__dash_memory(&g_inst);
    if (ptr && mem && mem->data) {
        int32_t tmp[64];
        (*env)->GetIntArrayRegion(env, values, 0, n, (jint*)tmp);
        memcpy(mem->data + ptr, tmp, (size_t)bytes);
        w2c_blood__dash_dash_set_settings(&g_inst, g_handle, (u64)ptr, (u32)n);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetHealth(
        JNIEnv* env, jobject thiz,
        jint ramUsedMb, jint ramTotalMb, jint zramMb,
        jint storageFreeTenths, jint storageTotalTenths,
        jint cpuFreqMhz, jint cpuTempC) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_health(
            &g_inst, g_handle,
            (u32)ramUsedMb, (u32)ramTotalMb, (u32)zramMb,
            (u32)storageFreeTenths, (u32)storageTotalTenths,
            (u32)cpuFreqMhz, (u32)cpuTempC);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetAdbWifi(
        JNIEnv* env, jobject thiz, jboolean enabled) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_adb_wifi(&g_inst, g_handle, enabled ? 1u : 0u);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeOnHwKey(
        JNIEnv* env, jobject thiz, jint keyCode, jint keyType, jlong elapsedMs) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_on_hw_key(
            &g_inst, g_handle, (u32)keyCode, (u32)keyType, (int64_t)elapsedMs);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetObd(
        JNIEnv* env, jobject thiz,
        jint connected, jint batteryTenths, jint coolantC, jint rpm, jint ecuSpeedKmh) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_obd(
            &g_inst, g_handle,
            (u32)connected, (u32)batteryTenths, (u32)coolantC,
            (u32)rpm, (u32)ecuSpeedKmh);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetGps(
        JNIEnv* env, jobject thiz,
        jint gpsState, jfloat speedKmh, jfloat tripKm, jint tripMin, jint avgKmh) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_gps(&g_inst, g_handle,
            (u32)gpsState, (f32)speedKmh, (f32)tripKm, (u32)tripMin, (u32)avgKmh);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeStepScv(
        JNIEnv* env, jobject thiz, jfloat dtS) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_step_scv(&g_inst, g_handle, (f32)dtS);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetTripMax(
        JNIEnv* env, jobject thiz, jint maxKmh) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_trip_max(&g_inst, g_handle, (u32)maxKmh);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetGpsExtra(
        JNIEnv* env, jobject thiz,
        jint latE5, jint lonE5, jint headingDeg,
        jint altitudeM, jint sats, jlong utcSec) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_gps_extra(&g_inst, g_handle,
            (u32)latE5, (u32)lonE5, (u32)headingDeg,
            (u32)altitudeM, (u32)sats, (u64)utcSec);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetClockInfo(
        JNIEnv* env, jobject thiz, jint tzOffsetMin) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_clock_info(&g_inst, g_handle, (u32)tzOffsetMin);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetHeadlights(
        JNIEnv* env, jobject thiz, jboolean on) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_headlights(&g_inst, g_handle, on ? 1u : 0u);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetClock(
        JNIEnv* env, jobject thiz, jint hour, jint minute, jint weekday, jint month, jint day) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_clock(&g_inst, g_handle,
            (u32)hour, (u32)minute, (u32)weekday, (u32)month, (u32)day);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetDateTime(
        JNIEnv* env, jobject thiz,
        jint hour, jint minute, jint weekday,
        jint year, jint month, jint day) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_datetime(&g_inst, g_handle,
            (u32)hour, (u32)minute, (u32)weekday,
            (u32)year, (u32)month, (u32)day);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetState(
        JNIEnv* env, jobject thiz,
        jint btState, jint carplayState, jint isPlaying,
        jint pairedCount, jint activePairedIdx,
        jstring btDevice, jstring trackTitle, jstring trackArtist, jstring toast) {
    (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    push_jstring_slot(env, 0, btDevice);
    push_jstring_slot(env, 1, trackTitle);
    push_jstring_slot(env, 2, trackArtist);
    push_jstring_slot(env, 3, toast);
    w2c_blood__dash_dash_set_state(
        &g_inst, g_handle,
        (u32)btState, (u32)carplayState, (u32)isPlaying,
        (u32)pairedCount, (u32)activePairedIdx);
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetCarPlayMode(
        JNIEnv* env, jobject thiz, jint wireless) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_carplay_mode(&g_inst, g_handle, (u32)wireless);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetString(
        JNIEnv* env, jobject thiz, jint slot, jstring value) {
    (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        push_jstring_slot(env, (int)slot, value);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetCall(
        JNIEnv* env, jobject thiz, jint state, jint elapsedSec, jint muted) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_call(
            &g_inst, g_handle, (u32)state, (u32)elapsedSec, (u32)muted);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetCallRoute(
        JNIEnv* env, jobject thiz, jint onPhone) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_call_route(&g_inst, g_handle, (u32)onPhone);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetBt(
        JNIEnv* env, jobject thiz,
        jint enabled, jint autoAnswer, jint scanning,
        jint serialAvailable, jint featureAvailable,
        jint adapterAvailable, jint serviceAvailable) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_bt(
            &g_inst, g_handle,
            (u32)enabled, (u32)autoAnswer, (u32)scanning,
            (u32)serialAvailable, (u32)featureAvailable,
            (u32)adapterAvailable, (u32)serviceAvailable);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeShowVolumeHud(
        JNIEnv* env, jobject thiz, jint pct, jint muted) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_show_volume_hud(
            &g_inst, g_handle, (u32)pct, (u32)muted);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetPlaybackPos(
        JNIEnv* env, jobject thiz, jint elapsedSec, jint durationSec) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_playback_pos(
            &g_inst, g_handle, (u32)elapsedSec, (u32)durationSec);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetWifi(
        JNIEnv* env, jobject thiz,
        jint enabled, jint connected, jint signal,
        jint count, jint savedMask, jint connIdx) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_wifi(
            &g_inst, g_handle,
            (u32)enabled, (u32)connected, (u32)signal,
            (u32)count, (u32)savedMask, (u32)connIdx);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetWifiExtra(
        JNIEnv* env, jobject thiz,
        jint securedMask,
        jint dbm0, jint dbm1, jint dbm2, jint dbm3,
        jint sig0, jint sig1, jint sig2, jint sig3) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_wifi_extra(
            &g_inst, g_handle,
            (u32)securedMask,
            (u32)dbm0, (u32)dbm1, (u32)dbm2, (u32)dbm3,
            (u32)sig0, (u32)sig1, (u32)sig2, (u32)sig3);
    }
    pthread_mutex_unlock(&g_lock);
}

static u32 copy_jstring_to_wb(JNIEnv* env, WasmBuf* wb, jstring value, jsize max_len, jsize* out_len) {
    *out_len = 0;
    if (!value || max_len <= 0) return 0u;
    u32 ptr = ensure_wasm_buf(wb, (u32)max_len, 4u);
    wasm_rt_memory_t* mem = w2c_blood__dash_memory(&g_inst);
    if (!ptr || !mem || !mem->data) return 0u;
    size_t len = jstring_to_utf8_bounded(env, value, mem->data + ptr, (size_t)max_len);
    if (len == 0) return 0u;
    *out_len = (jsize)len;
    return ptr;
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeFilesBegin(
        JNIEnv* env, jobject thiz,
        jint rootId, jint usbMounted, jstring subpath, jstring freeSpace) {
    (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    jsize sub_len = 0, free_len = 0;
    u32 sub_ptr = copy_jstring_to_wb(env, &g_wb_str, subpath, 512, &sub_len);
    u32 free_ptr = copy_jstring_to_wb(env, &g_wb_str2, freeSpace, 64, &free_len);
    w2c_blood__dash_dash_files_begin(
        &g_inst, g_handle, (u32)rootId, (u32)usbMounted,
        (u64)sub_ptr, (u32)sub_len, (u64)free_ptr, (u32)free_len);
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeFilesPushEntry(
        JNIEnv* env, jobject thiz,
        jint kindId, jstring name, jstring meta, jint hostIdx) {
    (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    jsize name_len = 0, meta_len = 0;
    u32 name_ptr = copy_jstring_to_wb(env, &g_wb_str, name, 256, &name_len);
    u32 meta_ptr = copy_jstring_to_wb(env, &g_wb_str2, meta, 64, &meta_len);
    w2c_blood__dash_dash_files_push_entry(
        &g_inst, g_handle, (u32)kindId,
        (u64)name_ptr, (u32)name_len, (u64)meta_ptr, (u32)meta_len,
        (u32)hostIdx);
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeFilesCommit(JNIEnv* env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_files_commit(&g_inst, g_handle);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jint JNICALL
Java_org_blooddash_car_DashActivity_nativeFilesIsHostSelected(
        JNIEnv* env, jobject thiz, jint hostIdx) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    u32 sel = w2c_blood__dash_dash_files_is_host_selected(&g_inst, g_handle, (u32)hostIdx);
    pthread_mutex_unlock(&g_lock);
    return (jint)sel;
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeFilesPaging(
        JNIEnv* env, jobject thiz, jint page, jint totalEntries) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_files_paging(&g_inst, g_handle, (u32)page, (u32)totalEntries);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeAppsBegin(JNIEnv* env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_apps_begin(&g_inst, g_handle);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeAppsPushEntry(
        JNIEnv* env, jobject thiz,
        jstring label, jstring packageName, jstring versionName, jstring categoryTag,
        jint isSystem, jint isProtected, jint favorite) {
    (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    jsize label_len = 0, pkg_len = 0, ver_len = 0, cat_len = 0;
    u32 label_ptr = copy_jstring_to_wb(env, &g_wb_str, label, 128, &label_len);
    u32 pkg_ptr = copy_jstring_to_wb(env, &g_wb_str2, packageName, 160, &pkg_len);
    u32 ver_ptr = copy_jstring_to_wb(env, &g_wb_str3, versionName, 64, &ver_len);
    u32 cat_ptr = copy_jstring_to_wb(env, &g_wb_str4, categoryTag, 32, &cat_len);
    w2c_blood__dash_dash_apps_push_entry(
        &g_inst, g_handle,
        (u64)label_ptr, (u32)label_len,
        (u64)pkg_ptr, (u32)pkg_len,
        (u64)ver_ptr, (u32)ver_len,
        (u64)cat_ptr, (u32)cat_len,
        (u32)isSystem, (u32)isProtected, (u32)favorite);
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeAppsCommit(JNIEnv* env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_apps_commit(&g_inst, g_handle);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeNotifsBegin(
        JNIEnv* env, jobject thiz, jint accessGranted) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_notifs_begin(&g_inst, g_handle, (u32)accessGranted);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeNotifsPush(
        JNIEnv* env, jobject thiz,
        jstring key, jstring app, jstring title, jstring text, jstring timeLabel,
        jint clearable) {
    (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    jsize key_len = 0, app_len = 0, title_len = 0, text_len = 0, time_len = 0;
    u32 key_ptr = copy_jstring_to_wb(env, &g_wb_str, key, 512, &key_len);
    u32 app_ptr = copy_jstring_to_wb(env, &g_wb_str2, app, 64, &app_len);
    u32 title_ptr = copy_jstring_to_wb(env, &g_wb_str3, title, 160, &title_len);
    u32 text_ptr = copy_jstring_to_wb(env, &g_wb_str4, text, 256, &text_len);
    u32 time_ptr = copy_jstring_to_wb(env, &g_wb_str5, timeLabel, 24, &time_len);
    w2c_blood__dash_dash_notifs_push(
        &g_inst, g_handle,
        (u64)key_ptr, (u32)key_len,
        (u64)app_ptr, (u32)app_len,
        (u64)title_ptr, (u32)title_len,
        (u64)text_ptr, (u32)text_len,
        (u64)time_ptr, (u32)time_len,
        (u32)clearable);
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeNotifsCommit(JNIEnv* env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_notifs_commit(&g_inst, g_handle);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetReturnPillState(
        JNIEnv* env, jobject thiz, jboolean granted) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_return_pill_state(&g_inst, g_handle, granted ? 1u : 0u);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetLocalMedia(
        JNIEnv* env, jobject thiz,
        jboolean active, jboolean playing, jint elapsedSec, jint durationSec) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_local_media(
            &g_inst, g_handle,
            active ? 1u : 0u, playing ? 1u : 0u,
            (u32)elapsedSec, (u32)durationSec);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetUsbState(
        JNIEnv* env, jobject thiz, jboolean mounted) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_usb_state(&g_inst, g_handle, mounted ? 1u : 0u);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetDefaultHome(
        JNIEnv* env, jobject thiz, jboolean isDefault) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (g_wasm_ready && g_handle) {
        w2c_blood__dash_dash_set_default_home(&g_inst, g_handle, isDefault ? 1u : 0u);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jint JNICALL
Java_org_blooddash_car_DashActivity_nativeFrame(JNIEnv* env, jobject thiz, jlong dtNs) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || !g_handle || !setup_gl()) {
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    u64 dt = dtNs > 0 ? (u64)dtNs : 0uLL;
    u32 flags = w2c_blood__dash_dash_frame(&g_inst, g_handle, dt);
    if ((flags & 1u) != 0u || g_quads_n == 0u) {
        pull_frame_buffers();
    }
    render_scene();
    pthread_mutex_unlock(&g_lock);
    return (jint)flags;
}
