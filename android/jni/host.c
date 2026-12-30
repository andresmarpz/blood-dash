#include <jni.h>
#include <GLES2/gl2.h>
#include <android/log.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "core_wasm.h"

#define TAG "BloodDash"

/*
 * Renderer conventions shared with the Blood core:
 * - Coordinates are surface pixels with the origin at the top-left.
 * - CMD_ROUND_RECT x,y,w,h are a bounding box; AA edge uses a 1px SDF.
 * - CMD_TEXT x anchors by flags & 3 (0 left, 1 center, 2 right). With
 *   flags bit 4 clear, y is the top of an ascent box and the baseline sits
 *   at ascentRatio * size_px below y. With bit 4 set, y is the vertical
 *   center of the cap height.
 * - CMD_ROUND_RECT is filled with a 1px SDF edge. CMD_BORDER_RECT is a
 *   same SDF ring of border_px width. CMD_CIRCLE is a centered circle.
 * - CMD_ICON x,y is the top-left corner of a size_px square.
 * - dash_touch kind: 0 down, 1 move, 2 up/cancel.
 */

#define FONT_FONT_PX 48.0f
#define FONT_CELL 64.0f
#define FONT_COLS 16
#define FONT_BASELINE 50.0f
#define FONT_PAD_X 4.0f

#define ICON_CELL 64.0f
#define ICON_COLS 4

typedef struct {
    float x, y, u, v;
} TexVertex;

typedef struct {
    GLuint prog;
    GLint u_view;
    GLint u_color;
} SolidShader;

typedef struct {
    GLuint prog;
    GLint u_view;
    GLint u_color;
    GLint u_rect;
    GLint u_radius;
    GLint u_border;
} RoundRectShader;

typedef struct {
    GLuint prog;
    GLint u_view;
    GLint u_color;
    GLint u_tex;
} TexShader;

static w2c_blood__dash g_inst;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_wasm_ready = 0;
static u32 g_cmd_off = 0;
static u32 g_str_off = 0;
static int g_width = 0;
static int g_height = 0;

/* String table layout shared with the Blood core (bytes from g_str_off). */
#define STR_BT_DEVICE_OFF 0u
#define STR_BT_DEVICE_CAP 64u
#define STR_TRACK_TITLE_OFF 64u
#define STR_TRACK_TITLE_CAP 128u
#define STR_TRACK_ARTIST_OFF 192u
#define STR_TRACK_ARTIST_CAP 128u
#define STR_STATUS_TOAST_OFF 320u
#define STR_STATUS_TOAST_CAP 64u
#define STR_PAIRED_OFF 384u
#define STR_PAIRED_CAP 64u
#define STR_PAIRED_MAX 4u

static uint8_t* g_font_pixels = NULL;
static int g_font_w = 0;
static int g_font_h = 0;
static float* g_advances = NULL;
static int g_advance_count = 0;
static float g_ascent_ratio = 0.80f;
static float g_cap_height_ratio = 0.714f;

static uint8_t* g_icon_pixels = NULL;
static int g_icon_w = 0;
static int g_icon_h = 0;

static int g_gl_ready = 0;
static RoundRectShader g_rr_shader;
static TexShader g_tex_shader;
static GLuint g_font_tex = 0;
static GLuint g_icon_tex = 0;

static TexVertex* g_verts = NULL;
static size_t g_verts_cap = 0;

static void log_err(const char* msg) {
    __android_log_print(ANDROID_LOG_ERROR, TAG, "%s", msg);
}

static GLuint compile_shader(GLenum type, const char* src) {
    GLuint shader = glCreateShader(type);
    glShaderSource(shader, 1, &src, NULL);
    glCompileShader(shader);
    GLint ok = 0;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[1024];
        GLsizei len = 0;
        glGetShaderInfoLog(shader, sizeof(log), &len, log);
        __android_log_print(ANDROID_LOG_ERROR, TAG, "shader compile failed: %.*s", (int)len, log);
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

static GLuint link_program(const char* vs_src, const char* fs_src) {
    GLuint vs = compile_shader(GL_VERTEX_SHADER, vs_src);
    if (!vs) return 0;
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, fs_src);
    if (!fs) {
        glDeleteShader(vs);
        return 0;
    }
    GLuint prog = glCreateProgram();
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    glBindAttribLocation(prog, 0, "a_pos");
    glBindAttribLocation(prog, 1, "a_uv");
    glLinkProgram(prog);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = 0;
    glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[1024];
        GLsizei len = 0;
        glGetProgramInfoLog(prog, sizeof(log), &len, log);
        __android_log_print(ANDROID_LOG_ERROR, TAG, "program link failed: %.*s", (int)len, log);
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

    static const char* rr_vs =
        "attribute vec2 a_pos;"
        "uniform vec2 u_view;"
        "varying vec2 v_pos;"
        "void main() {"
        "  v_pos = a_pos;"
        "  vec2 p = a_pos / u_view;"
        "  gl_Position = vec4(p.x * 2.0 - 1.0, 1.0 - p.y * 2.0, 0.0, 1.0);"
        "}";

    static const char* rr_fs =
        "precision highp float;"
        "varying vec2 v_pos;"
        "uniform vec4 u_rect;"
        "uniform float u_radius;"
        "uniform float u_border;"
        "uniform vec4 u_color;"
        "void main() {"
        "  vec2 center = u_rect.xy + u_rect.zw * 0.5;"
        "  vec2 halfSize = u_rect.zw * 0.5;"
        "  vec2 q = abs(v_pos - center) - halfSize + vec2(u_radius);"
        "  float d = length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - u_radius;"
        "  float outer_a = clamp(0.5 - d, 0.0, 1.0);"
        "  float a = outer_a;"
        "  if (u_border > 0.0) {"
        "    float inner_a = clamp(0.5 - (d + u_border), 0.0, 1.0);"
        "    a = outer_a - inner_a;"
        "  }"
        "  gl_FragColor = vec4(u_color.rgb, u_color.a * a);"
        "}";

    static const char* tex_vs =
        "attribute vec2 a_pos;"
        "attribute vec2 a_uv;"
        "uniform vec2 u_view;"
        "varying vec2 v_uv;"
        "void main() {"
        "  v_uv = a_uv;"
        "  vec2 p = a_pos / u_view;"
        "  gl_Position = vec4(p.x * 2.0 - 1.0, 1.0 - p.y * 2.0, 0.0, 1.0);"
        "}";

    static const char* tex_fs =
        "precision mediump float;"
        "varying vec2 v_uv;"
        "uniform sampler2D u_tex;"
        "uniform vec4 u_color;"
        "void main() {"
        "  float a = texture2D(u_tex, v_uv).a;"
        "  gl_FragColor = vec4(u_color.rgb, u_color.a * a);"
        "}";

    g_rr_shader.prog = link_program(rr_vs, rr_fs);
    g_tex_shader.prog = link_program(tex_vs, tex_fs);
    if (!g_rr_shader.prog || !g_tex_shader.prog) {
        log_err("failed to create GL shaders");
        return 0;
    }

    g_rr_shader.u_view = glGetUniformLocation(g_rr_shader.prog, "u_view");
    g_rr_shader.u_color = glGetUniformLocation(g_rr_shader.prog, "u_color");
    g_rr_shader.u_rect = glGetUniformLocation(g_rr_shader.prog, "u_rect");
    g_rr_shader.u_radius = glGetUniformLocation(g_rr_shader.prog, "u_radius");
    g_rr_shader.u_border = glGetUniformLocation(g_rr_shader.prog, "u_border");

    g_tex_shader.u_view = glGetUniformLocation(g_tex_shader.prog, "u_view");
    g_tex_shader.u_color = glGetUniformLocation(g_tex_shader.prog, "u_color");
    g_tex_shader.u_tex = glGetUniformLocation(g_tex_shader.prog, "u_tex");

    if (g_font_pixels && g_font_w > 0 && g_font_h > 0) {
        g_font_tex = make_alpha_texture(g_font_pixels, g_font_w, g_font_h);
    }
    if (g_icon_pixels && g_icon_w > 0 && g_icon_h > 0) {
        g_icon_tex = make_alpha_texture(g_icon_pixels, g_icon_w, g_icon_h);
    }

    g_gl_ready = 1;
    return 1;
}

static void ensure_verts(size_t count) {
    if (count <= g_verts_cap) return;
    size_t new_cap = g_verts_cap ? g_verts_cap : 1024;
    while (new_cap < count) new_cap *= 2;
    TexVertex* resized = (TexVertex*)realloc(g_verts, new_cap * sizeof(TexVertex));
    if (!resized) {
        log_err("vertex buffer allocation failed");
        return;
    }
    g_verts = resized;
    g_verts_cap = new_cap;
}

static size_t append_quad(TexVertex* out, size_t n,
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

static void draw_tex_quads(const TexVertex* verts, size_t count, GLuint tex,
                           GLuint prog, GLint u_view, GLint u_color, GLint u_tex,
                           uint32_t rgba) {
    if (!verts || count == 0 || !tex || !prog) return;
    glUseProgram(prog);
    glUniform2f(u_view, (float)g_width, (float)g_height);
    glUniform4f(u_color,
                ((rgba >> 24) & 255) / 255.0f,
                ((rgba >> 16) & 255) / 255.0f,
                ((rgba >> 8) & 255) / 255.0f,
                (rgba & 255) / 255.0f);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, tex);
    if (u_tex >= 0) glUniform1i(u_tex, 0);

    glEnableVertexAttribArray(0);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, sizeof(TexVertex),
                          &verts[0].x);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, sizeof(TexVertex),
                          &verts[0].u);
    glDrawArrays(GL_TRIANGLES, 0, (GLsizei)count);
    glDisableVertexAttribArray(1);
    glDisableVertexAttribArray(0);
}

static void draw_round_rect_styled(int32_t x, int32_t y, int32_t w, int32_t h,
                                  int32_t radius, float border_px, uint32_t rgba) {
    if (w <= 0 || h <= 0) return;
    float fx = (float)x;
    float fy = (float)y;
    float fw = (float)w;
    float fh = (float)h;
    float r = (float)radius;
    float max_r = (fw < fh ? fw : fh) * 0.5f;
    if (r < 0.0f) r = 0.0f;
    if (r > max_r) r = max_r;
    if (border_px < 0.0f) border_px = 0.0f;

    float x0 = fx - 1.0f;
    float y0 = fy - 1.0f;
    float x1 = fx + fw + 1.0f;
    float y1 = fy + fh + 1.0f;
    float verts[12] = {
        x0, y0, x1, y0, x0, y1,
        x1, y0, x1, y1, x0, y1
    };

    if (!g_rr_shader.prog) return;
    glUseProgram(g_rr_shader.prog);
    glUniform2f(g_rr_shader.u_view, (float)g_width, (float)g_height);
    glUniform4f(g_rr_shader.u_color,
                ((rgba >> 24) & 255) / 255.0f,
                ((rgba >> 16) & 255) / 255.0f,
                ((rgba >> 8) & 255) / 255.0f,
                (rgba & 255) / 255.0f);
    glUniform4f(g_rr_shader.u_rect, fx, fy, fw, fh);
    glUniform1f(g_rr_shader.u_radius, r);
    glUniform1f(g_rr_shader.u_border, border_px);

    glEnableVertexAttribArray(0);
    glDisableVertexAttribArray(1);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 2 * sizeof(float), verts);
    glDrawArrays(GL_TRIANGLES, 0, 6);
    glDisableVertexAttribArray(0);
}

static void draw_round_rect(int32_t x, int32_t y, int32_t w, int32_t h,
                            int32_t radius, uint32_t rgba) {
    draw_round_rect_styled(x, y, w, h, radius, 0.0f, rgba);
}

static void draw_border_rect(int32_t x, int32_t y, int32_t w, int32_t h,
                             int32_t radius, int32_t border_px, uint32_t rgba) {
    if (border_px <= 0) return;
    draw_round_rect_styled(x, y, w, h, radius, (float)border_px, rgba);
}

static void draw_circle(int32_t cx, int32_t cy, int32_t radius, uint32_t rgba) {
    if (radius <= 0) return;
    draw_round_rect_styled(cx - radius, cy - radius, radius * 2, radius * 2,
                           radius, 0.0f, rgba);
}

static int utf8_next(const uint8_t* s, int len, int* pos) {
    int i = *pos;
    if (i >= len) return -1;
    uint32_t c = s[i++];
    if (c < 0x80) {
        *pos = i;
        return (int)c;
    }
    int extra = 0;
    uint32_t cp = 0;
    if ((c & 0xE0) == 0xC0) {
        cp = c & 0x1F;
        extra = 1;
    } else if ((c & 0xF0) == 0xE0) {
        cp = c & 0x0F;
        extra = 2;
    } else if ((c & 0xF8) == 0xF0) {
        cp = c & 0x07;
        extra = 3;
    } else {
        *pos = i;
        return 0xFFFD;
    }
    for (int k = 0; k < extra; k++) {
        if (i >= len) {
            *pos = len;
            return 0xFFFD;
        }
        uint8_t b = s[i++];
        if ((b & 0xC0) != 0x80) {
            *pos = i;
            return 0xFFFD;
        }
        cp = (cp << 6) | (b & 0x3F);
    }
    *pos = i;
    return (int)cp;
}

static int glyph_for_codepoint(int cp) {
    if (cp < 32) return 0;
    if (cp <= 126) return cp - 32;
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
        default: return 31;
    }
}

static void draw_text(int32_t x, int32_t y, int32_t size_px, uint32_t rgba,
                      int32_t flags, const uint8_t* text, int32_t byte_len) {
    if (!g_font_tex || !g_advances || size_px <= 0 || byte_len <= 0) return;
    if (!text) return;

    float scale = (float)size_px / FONT_FONT_PX;

    float total = 0.0f;
    int pos = 0;
    while (pos < byte_len) {
        int cp = utf8_next(text, byte_len, &pos);
        if (cp < 0) break;
        int g = glyph_for_codepoint(cp);
        if (g >= 0 && g < g_advance_count) {
            total += g_advances[g] * scale;
        } else {
            total += 0.6f * (float)size_px;
        }
    }

    int hflags = flags & 3;
    float pen_x;
    if (hflags == 1) {
        pen_x = (float)x - total * 0.5f;
    } else if (hflags == 2) {
        pen_x = (float)x - total;
    } else {
        pen_x = (float)x;
    }

    float fsize = (float)size_px;
    float baseline;
    if (flags & 4) {
        baseline = (float)y + g_cap_height_ratio * fsize * 0.5f;
    } else {
        baseline = (float)y + g_ascent_ratio * fsize;
    }

    float cell_px = FONT_CELL * scale;
    float top = baseline - FONT_BASELINE * scale;
    float glyph_pad = FONT_PAD_X * scale;
    float atlas_w = (float)g_font_w;
    float atlas_h = (float)g_font_h;
    float cell_u = FONT_CELL / atlas_w;
    float cell_v = FONT_CELL / atlas_h;

    ensure_verts((size_t)byte_len * 6);
    if (!g_verts) return;
    size_t n = 0;
    pos = 0;
    while (pos < byte_len) {
        int cp = utf8_next(text, byte_len, &pos);
        if (cp < 0) break;
        int g = glyph_for_codepoint(cp);
        if (g < 0 || g >= g_advance_count) {
            pen_x += 0.6f * (float)size_px;
            continue;
        }
        int col = g % FONT_COLS;
        int row = g / FONT_COLS;
        float u0 = col * cell_u;
        float v0 = row * cell_v;
        float u1 = u0 + cell_u;
        float v1 = v0 + cell_v;
        float x0 = pen_x - glyph_pad;
        float y0 = top;
        n = append_quad(g_verts, n, x0, y0, x0 + cell_px, y0 + cell_px, u0, v0, u1, v1);
        pen_x += g_advances[g] * scale;
    }

    draw_tex_quads(g_verts, n, g_font_tex, g_tex_shader.prog,
                   g_tex_shader.u_view, g_tex_shader.u_color, g_tex_shader.u_tex,
                   rgba);
}

static void draw_icon(int32_t icon_id, int32_t x, int32_t y, int32_t size_px,
                      uint32_t rgba) {
    if (!g_icon_tex || icon_id < 1 || icon_id > 13 || size_px <= 0) return;
    int index = icon_id - 1;
    int col = index % ICON_COLS;
    int row = index / ICON_COLS;
    float atlas_w = (float)g_icon_w;
    float atlas_h = (float)g_icon_h;
    float u0 = (col * ICON_CELL) / atlas_w;
    float v0 = (row * ICON_CELL) / atlas_h;
    float u1 = u0 + ICON_CELL / atlas_w;
    float v1 = v0 + ICON_CELL / atlas_h;

    ensure_verts(6);
    if (!g_verts) return;
    size_t n = 0;
    float x0 = (float)x;
    float y0 = (float)y;
    float x1 = x0 + (float)size_px;
    float y1 = y0 + (float)size_px;
    n = append_quad(g_verts, n, x0, y0, x1, y1, u0, v0, u1, v1);
    draw_tex_quads(g_verts, n, g_icon_tex, g_tex_shader.prog,
                   g_tex_shader.u_view, g_tex_shader.u_color, g_tex_shader.u_tex,
                   rgba);
}

static int32_t read_i32(const uint8_t* data, uint64_t offset, uint64_t limit,
                        int* ok) {
    if (offset + 4 > limit) {
        *ok = 0;
        return 0;
    }
    int32_t v;
    memcpy(&v, data + offset, 4);
    return v;
}

static void render_commands(const uint8_t* base, uint64_t len) {
    const uint8_t* buf = base + g_cmd_off;
    uint64_t off = 0;
    int ok = 1;

    glViewport(0, 0, g_width, g_height);
    glDisable(GL_DEPTH_TEST);
    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);

    while (ok && off + 4 <= len) {
        int32_t op = read_i32(buf, off, len, &ok);
        off += 4;
        if (!ok) break;

        if (op == 1) {
            int32_t rgba = read_i32(buf, off, len, &ok);
            off += 4;
            if (!ok) break;
            uint32_t c = (uint32_t)rgba;
            glClearColor(((c >> 24) & 255) / 255.0f,
                         ((c >> 16) & 255) / 255.0f,
                         ((c >> 8) & 255) / 255.0f,
                         (c & 255) / 255.0f);
            glClear(GL_COLOR_BUFFER_BIT);
        } else if (op == 2) {
            int32_t x = read_i32(buf, off, len, &ok);
            int32_t y = read_i32(buf, off + 4, len, &ok);
            int32_t w = read_i32(buf, off + 8, len, &ok);
            int32_t h = read_i32(buf, off + 12, len, &ok);
            int32_t radius = read_i32(buf, off + 16, len, &ok);
            int32_t rgba = read_i32(buf, off + 20, len, &ok);
            off += 24;
            if (!ok) break;
            draw_round_rect(x, y, w, h, radius, (uint32_t)rgba);
        } else if (op == 3) {
            int32_t x = read_i32(buf, off, len, &ok);
            int32_t y = read_i32(buf, off + 4, len, &ok);
            int32_t size_px = read_i32(buf, off + 8, len, &ok);
            int32_t rgba = read_i32(buf, off + 12, len, &ok);
            int32_t flags = read_i32(buf, off + 16, len, &ok);
            int32_t byte_len = read_i32(buf, off + 20, len, &ok);
            off += 24;
            if (!ok || byte_len < 0) break;
            uint64_t padded = ((uint64_t)byte_len + 3u) & ~3ull;
            if (off + padded > len) break;
            draw_text(x, y, size_px, (uint32_t)rgba, flags, buf + off, byte_len);
            off += padded;
        } else if (op == 4) {
            int32_t icon_id = read_i32(buf, off, len, &ok);
            int32_t x = read_i32(buf, off + 4, len, &ok);
            int32_t y = read_i32(buf, off + 8, len, &ok);
            int32_t size_px = read_i32(buf, off + 12, len, &ok);
            int32_t rgba = read_i32(buf, off + 16, len, &ok);
            off += 20;
            if (!ok) break;
            draw_icon(icon_id, x, y, size_px, (uint32_t)rgba);
        } else if (op == 5) {
            int32_t x = read_i32(buf, off, len, &ok);
            int32_t y = read_i32(buf, off + 4, len, &ok);
            int32_t w = read_i32(buf, off + 8, len, &ok);
            int32_t h = read_i32(buf, off + 12, len, &ok);
            int32_t radius = read_i32(buf, off + 16, len, &ok);
            int32_t border_px = read_i32(buf, off + 20, len, &ok);
            int32_t rgba = read_i32(buf, off + 24, len, &ok);
            off += 28;
            if (!ok) break;
            draw_border_rect(x, y, w, h, radius, border_px, (uint32_t)rgba);
        } else if (op == 6) {
            int32_t cx = read_i32(buf, off, len, &ok);
            int32_t cy = read_i32(buf, off + 4, len, &ok);
            int32_t radius = read_i32(buf, off + 8, len, &ok);
            int32_t rgba = read_i32(buf, off + 12, len, &ok);
            off += 16;
            if (!ok) break;
            draw_circle(cx, cy, radius, (uint32_t)rgba);
        } else {
            __android_log_print(ANDROID_LOG_ERROR, TAG, "unknown draw op %d", op);
            break;
        }
    }
}

static void copy_byte_array(JNIEnv* env, jbyteArray array, uint8_t** dst,
                            int* dst_w, int* dst_h, int w, int h) {
    if (!array || w <= 0 || h <= 0) return;
    jsize len = (*env)->GetArrayLength(env, array);
    size_t need = (size_t)w * (size_t)h;
    if ((size_t)len < need) {
        log_err("atlas array too small");
        return;
    }
    uint8_t* copy = (uint8_t*)malloc(need);
    if (!copy) return;
    (*env)->GetByteArrayRegion(env, array, 0, (jsize)need, (jbyte*)copy);
    free(*dst);
    *dst = copy;
    *dst_w = w;
    *dst_h = h;
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeGLContextCreated(JNIEnv* env, jobject thiz) {
    (void)env;
    (void)thiz;
    g_gl_ready = 0;
    g_font_tex = 0;
    g_icon_tex = 0;
    g_rr_shader.prog = 0;
    g_tex_shader.prog = 0;
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeInit(
        JNIEnv* env, jobject thiz,
        jint width, jint height,
        jbyteArray fontPixels, jint fontW, jint fontH, jfloatArray advances,
        jfloat ascentRatio, jfloat capHeightRatio,
        jbyteArray iconPixels, jint iconW, jint iconH) {
    (void)thiz;
    if (width <= 0 || height <= 0) return;

    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready) {
        wasm_rt_init();
        wasm2c_blood__dash_instantiate(&g_inst);
        w2c_blood__dash_0x5F_wasm_call_ctors(&g_inst);
        g_wasm_ready = 1;
    }

    copy_byte_array(env, fontPixels, &g_font_pixels, &g_font_w, &g_font_h,
                    (int)fontW, (int)fontH);
    copy_byte_array(env, iconPixels, &g_icon_pixels, &g_icon_w, &g_icon_h,
                    (int)iconW, (int)iconH);

    if (advances) {
        jsize count = (*env)->GetArrayLength(env, advances);
        float* copy = (float*)malloc((size_t)count * sizeof(float));
        if (copy) {
            (*env)->GetFloatArrayRegion(env, advances, 0, count, copy);
            free(g_advances);
            g_advances = copy;
            g_advance_count = (int)count;
        }
    }

    g_ascent_ratio = ascentRatio > 0.0f ? (float)ascentRatio : 0.80f;
    g_cap_height_ratio = capHeightRatio > 0.0f ? (float)capHeightRatio : 0.714f;

    g_width = (int)width;
    g_height = (int)height;
    g_cmd_off = w2c_blood__dash_dash_init(&g_inst, (u32)width, (u32)height);
    g_str_off = w2c_blood__dash_dash_str_ptr(&g_inst);

    g_gl_ready = 0;
    g_font_tex = 0;
    g_icon_tex = 0;
    g_rr_shader.prog = 0;
    g_tex_shader.prog = 0;
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jint JNICALL
Java_org_blooddash_car_DashActivity_nativeTouch(
        JNIEnv* env, jobject thiz, jint kind, jint x, jint y) {
    (void)env;
    (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready) {
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    u32 code = w2c_blood__dash_dash_touch(&g_inst, (u32)kind, (u32)x, (u32)y);
    pthread_mutex_unlock(&g_lock);
    return (jint)code;
}

static size_t utf8_trim_partial(const uint8_t* s, size_t n) {
    if (n == 0) return 0;
    size_t i = n;
    while (i > 0 && (s[i - 1] & 0xC0) == 0x80) i--;
    if (i == 0) return 0;
    uint8_t lead = s[i - 1];
    size_t need = 1;
    if ((lead & 0xE0) == 0xC0) {
        need = 2;
    } else if ((lead & 0xF0) == 0xE0) {
        need = 3;
    } else if ((lead & 0xF8) == 0xF0) {
        need = 4;
    }
    if (n - (i - 1) < need) return i - 1;
    return n;
}

static void write_string_slot(JNIEnv* env, jstring value, uint8_t* mem_data,
                              uint64_t mem_size, uint64_t rel_off, size_t cap) {
    if (!mem_data || cap == 0) return;
    if ((uint64_t)g_str_off + rel_off + (uint64_t)cap > mem_size) return;
    uint8_t* dst = mem_data + g_str_off + rel_off;
    memset(dst, 0, cap);
    if (!value) return;

    jsize len = (*env)->GetStringUTFLength(env, value);
    if (len <= 0) return;
    const char* chars = (*env)->GetStringUTFChars(env, value, NULL);
    if (!chars) return;

    size_t copy = (size_t)len;
    if (copy > cap - 1) copy = cap - 1;
    memcpy(dst, chars, copy);
    copy = utf8_trim_partial(dst, copy);
    dst[copy] = '\0';
    (*env)->ReleaseStringUTFChars(env, value, chars);
}

static int clamp_int(jint v, int lo, int hi) {
    if (v < lo) return lo;
    if (v > hi) return hi;
    return (int)v;
}

JNIEXPORT void JNICALL
Java_org_blooddash_car_DashActivity_nativeSetState(
        JNIEnv* env, jobject thiz,
        jint btState, jint carplayState, jint isPlaying,
        jint pairedCount, jint activePairedIdx,
        jstring btDevice, jstring trackTitle, jstring trackArtist,
        jstring toast, jobjectArray pairedNames) {
    (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready) {
        pthread_mutex_unlock(&g_lock);
        return;
    }
    wasm_rt_memory_t* mem = w2c_blood__dash_memory(&g_inst);
    if (mem && mem->data) {
        uint8_t* data = mem->data;
        uint64_t size = mem->size;
        write_string_slot(env, btDevice, data, size, STR_BT_DEVICE_OFF, STR_BT_DEVICE_CAP);
        write_string_slot(env, trackTitle, data, size, STR_TRACK_TITLE_OFF, STR_TRACK_TITLE_CAP);
        write_string_slot(env, trackArtist, data, size, STR_TRACK_ARTIST_OFF, STR_TRACK_ARTIST_CAP);
        write_string_slot(env, toast, data, size, STR_STATUS_TOAST_OFF, STR_STATUS_TOAST_CAP);

        jsize name_count = pairedNames ? (*env)->GetArrayLength(env, pairedNames) : 0;
        for (int i = 0; i < (int)STR_PAIRED_MAX; i++) {
            uint64_t off = STR_PAIRED_OFF + (uint64_t)i * (uint64_t)STR_PAIRED_CAP;
            jstring name = NULL;
            if (i < (int)name_count) {
                name = (jstring)(*env)->GetObjectArrayElement(env, pairedNames, i);
            }
            write_string_slot(env, name, data, size, off, STR_PAIRED_CAP);
            if (name) (*env)->DeleteLocalRef(env, name);
        }
    }

    w2c_blood__dash_dash_set_state(
            &g_inst,
            (u32)clamp_int(btState, 0, 3),
            (u32)clamp_int(carplayState, 0, 3),
            (u32)clamp_int(isPlaying, 0, 1),
            (u32)clamp_int(pairedCount, 0, (int)STR_PAIRED_MAX),
            (u32)clamp_int(activePairedIdx, 0, (int)STR_PAIRED_MAX - 1));
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jint JNICALL
Java_org_blooddash_car_DashActivity_nativeFrame(
        JNIEnv* env, jobject thiz, jint hour, jint minute, jint dtMs) {
    (void)env;
    (void)thiz;
    pthread_mutex_lock(&g_lock);
    if (!g_wasm_ready || g_width <= 0 || g_height <= 0) {
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    if (!setup_gl()) {
        pthread_mutex_unlock(&g_lock);
        return 0;
    }

    u32 len = w2c_blood__dash_dash_frame(&g_inst, (u32)hour, (u32)minute, (u32)dtMs);

    wasm_rt_memory_t* mem = w2c_blood__dash_memory(&g_inst);
    if (!mem || !mem->data || g_cmd_off >= mem->size) {
        pthread_mutex_unlock(&g_lock);
        return (jint)len;
    }

    uint64_t available = mem->size - g_cmd_off;
    uint64_t clamped = (uint64_t)len;
    if (clamped > available) clamped = available;

    render_commands(mem->data, clamped);
    pthread_mutex_unlock(&g_lock);
    return (jint)len;
}
