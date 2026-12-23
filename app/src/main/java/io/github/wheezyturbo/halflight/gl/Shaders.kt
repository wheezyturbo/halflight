package io.github.wheezyturbo.halflight.gl

import io.github.wheezyturbo.halflight.core.HalfLog

/**
 * Every shader in the app. Pictures are addressed in "sensor space": (0,0) is the first pixel the
 * sensor reads out and (1,1) the last, whatever way the phone is held.
 */
object Shaders {
    /** The kind of picture a shader reads. */
    enum class Input { CAMERA_LOG, CAMERA_PLAIN, CAMERA_HLG_YUV, CAMERA_HLG, TEXTURE_LOG }

    const val VERTEX = """#version 300 es
uniform int uTurn;
uniform bool uMirror;
uniform vec4 uView;   // centre x, centre y, zoom, unused
uniform vec4 uCrop;   // offset x, y and size x, y in sensor space
out vec2 vUv;
void main() {
  vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
  gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
  vec2 q = vec2(p.x, 1.0 - p.y);
  if (uMirror) q.x = 1.0 - q.x;
  q = uView.xy + (q - 0.5) / uView.z;
  vec2 s = q;
  if (uTurn == 90) s = vec2(q.y, 1.0 - q.x);
  else if (uTurn == 180) s = 1.0 - q;
  else if (uTurn == 270) s = vec2(1.0 - q.y, q.x);
  vUv = uCrop.xy + s * uCrop.zw;
}
"""

    // Brightens past the point where the sensor's own ISO stops. At 1 or less the picture is untouched.
    private const val GAIN = """uniform float uGain;
vec3 readLog(vec2 uv) {
  vec3 y = fromCamera(uv);
  return uGain > 1.0 ? halflogEncode(halflogDecode(y) * uGain) : y;
}
"""

    private fun head(input: Input): String {
        val ext = when (input) {
            Input.CAMERA_LOG, Input.CAMERA_PLAIN, Input.CAMERA_HLG -> "#extension GL_OES_EGL_image_external_essl3 : require\n"
            Input.CAMERA_HLG_YUV -> "#extension GL_EXT_YUV_target : require\n"
            Input.TEXTURE_LOG -> ""
        }
        val sampler = when (input) {
            Input.CAMERA_LOG, Input.CAMERA_PLAIN, Input.CAMERA_HLG -> "samplerExternalOES"
            Input.CAMERA_HLG_YUV -> "__samplerExternal2DY2YEXT"
            Input.TEXTURE_LOG -> "sampler2D"
        }
        val read = when (input) {
            Input.CAMERA_LOG, Input.TEXTURE_LOG -> "vec3 fromCamera(vec2 uv) { return texture(uTex, uv).rgb; }"
            Input.CAMERA_PLAIN -> """
vec3 fromCamera(vec2 uv) {
  vec3 v = texture(uTex, uv).rgb;
  vec3 lin = mix(v / 12.92, pow((v + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), v));
  return halflogEncode(lin * 1.15);
}"""
            Input.CAMERA_HLG_YUV -> """
vec3 fromCamera(vec2 uv) {
  vec3 y = texture(uTex, uv).xyz;
  float l = (y.x - 0.06256) * 1.16781;
  float u = (y.y - 0.50049) * 1.14174;
  float v = (y.z - 0.50049) * 1.14174;
  return hlgToLog(vec3(l + 1.4746 * v, l - 0.16455 * u - 0.57135 * v, l + 1.8814 * u));
}"""
            Input.CAMERA_HLG -> "vec3 fromCamera(vec2 uv) { return hlgToLog(texture(uTex, uv).rgb); }"
        }
        val hlg = if (input == Input.CAMERA_HLG || input == Input.CAMERA_HLG_YUV) """
vec3 hlgToLog(vec3 e) {
  e = clamp(e, 0.0, 1.0);
  vec3 lin = mix(e * e / 3.0, (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0, step(vec3(0.5), e));
  lin /= 0.265;
  // Rec.2020 colours into Rec.709.
  vec3 c = vec3(dot(lin, vec3(1.6605, -0.5876, -0.0728)),
                dot(lin, vec3(-0.1246, 1.1329, -0.0083)),
                dot(lin, vec3(-0.0182, -0.1006, 1.1187)));
  return halflogEncode(c);
}""" else ""
        return "#version 300 es\n$ext" + "precision highp float;\nprecision highp int;\nprecision highp sampler3D;\n" +
            "uniform highp $sampler uTex;\nin vec2 vUv;\nlayout(location = 0) out vec4 oColor;\n" + HalfLog.GLSL + hlg + read + "\n" + GAIN +
            "const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);\n"
    }

    /** The picture that goes into the file. */
    fun record(input: Input) = head(input) + """
uniform sampler3D uLut;
uniform bool uUseLut;
uniform float uLutSize;
uniform float uDither;
float hash(vec2 p) {
  vec3 q = fract(vec3(p.xyx) * 0.1031);
  q += dot(q, q.yzx + 33.33);
  return fract((q.x + q.y) * q.z);
}
void main() {
  vec3 s = clamp(readLog(vUv), 0.0, 1.0);
  if (uUseLut) s = texture(uLut, s * (uLutSize - 1.0) / uLutSize + 0.5 / uLutSize).rgb;
  // A grain of noise smaller than one step hides banding in skies.
  float n = hash(gl_FragCoord.xy) - 0.5;
  oColor = vec4(s + n * uDither, 1.0);
}
"""

    /** The picture on the screen, with the helpers drawn into it. */
    fun preview(input: Input) = head(input) + """
uniform sampler3D uLut;
uniform bool uUseLut;
uniform float uLutSize;
uniform vec2 uTexel;
uniform bool uPeaking;
uniform vec3 uPeakColor;
uniform float uPeakLevel;
uniform bool uZebra;
uniform float uZebraLevel;
uniform bool uFalse;
uniform float uStripe;
float lum(vec2 uv) { return dot(readLog(uv), LUMA); }
vec3 falseColor(float y) {
  float stops = log2(max(exp2((y - 0.6795) / 0.127) - 0.0405, 0.0001) / 0.18);
  if (y > 0.925) return vec3(0.93, 0.16, 0.18);
  if (stops > 3.5) return vec3(0.96, 0.78, 0.22);
  if (stops > 0.6 && stops < 1.4) return vec3(0.95, 0.60, 0.68);
  if (abs(stops) < 0.25) return vec3(0.30, 0.74, 0.42);
  if (stops < -5.0) return vec3(0.42, 0.20, 0.62);
  if (stops < -3.5) return vec3(0.20, 0.36, 0.80);
  return vec3(clamp((y - 0.09) / 0.83, 0.0, 1.0));
}
void main() {
  vec3 s = clamp(readLog(vUv), 0.0, 1.0);
  vec3 c = s;
  if (uUseLut) c = texture(uLut, s * (uLutSize - 1.0) / uLutSize + 0.5 / uLutSize).rgb;
  if (uFalse) c = falseColor(dot(s, LUMA));
  if (uPeaking) {
    float a = lum(vUv + uTexel * vec2(-1.0, -1.0)), b = lum(vUv + uTexel * vec2(0.0, -1.0)), d = lum(vUv + uTexel * vec2(1.0, -1.0));
    float e = lum(vUv + uTexel * vec2(-1.0, 0.0)), f = lum(vUv + uTexel * vec2(1.0, 0.0));
    float g = lum(vUv + uTexel * vec2(-1.0, 1.0)), h = lum(vUv + uTexel * vec2(0.0, 1.0)), i = lum(vUv + uTexel * vec2(1.0, 1.0));
    vec2 grad = vec2(d + 2.0 * f + i - a - 2.0 * e - g, g + 2.0 * h + i - a - 2.0 * b - d);
    float m = smoothstep(uPeakLevel, uPeakLevel * 1.6, length(grad));
    c = mix(c, uPeakColor, m);
  }
  if (uZebra && max(s.r, max(s.g, s.b)) > uZebraLevel) {
    float w = mod(gl_FragCoord.x + gl_FragCoord.y, uStripe * 2.0);
    c = mix(c, vec3(w < uStripe ? 0.0 : 1.0), 0.75);
  }
  oColor = vec4(c, 1.0);
}
"""

    /** A tiny copy of the log picture, read back for the scopes and auto exposure. */
    fun meter(input: Input) = head(input) + """
uniform vec2 uTexel;
void main() {
  vec3 s = readLog(vUv) * 0.4;
  s += readLog(vUv + uTexel * vec2(0.31, 0.17)) * 0.15 + readLog(vUv + uTexel * vec2(-0.31, -0.17)) * 0.15;
  s += readLog(vUv + uTexel * vec2(-0.17, 0.31)) * 0.15 + readLog(vUv + uTexel * vec2(0.17, -0.31)) * 0.15;
  oColor = vec4(clamp(s, 0.0, 1.0), 1.0);
}
"""

    /**
     * Builds a HalfLog picture from raw sensor values. For 4K it fills in the missing colours with
     * the Malvar, He and Cutler 5x5 filters. For 1080p each output pixel has its own red, green and
     * blue sensor pixels, which needs no guessing at all.
     */
    fun develop(packed10: Boolean, half: Boolean) = """#version 300 es
precision highp float;
precision highp int;
precision highp usampler2D;
uniform highp usampler2D uRaw;
uniform highp sampler2D uShade;
uniform ivec2 uOrigin;
uniform ivec2 uRed;      // where red sits in each 2x2 block
uniform vec4 uBlack;     // black level for each spot of the 2x2 block, row by row
uniform float uWhite;
uniform vec4 uGains;     // red, green, green, blue
uniform mat3 uMatrix;
uniform vec2 uRawSize;
layout(location = 0) out vec4 oColor;
${HalfLog.GLSL}
float px(ivec2 p) {
${if (packed10) """
  int group = (p.x >> 2) * 5;
  int k = p.x & 3;
  uint hi = texelFetch(uRaw, ivec2(group + k, p.y), 0).r;
  uint lo = texelFetch(uRaw, ivec2(group + 4, p.y), 0).r;
  float v = float((hi << 2u) | ((lo >> uint(k * 2)) & 3u));""" else """
  float v = float(texelFetch(uRaw, p, 0).r);"""}
  ivec2 q = p & 1;
  float bl = uBlack[q.y * 2 + q.x];
  return max(v - bl, -bl) / (uWhite - bl);
}
void main() {
  vec3 c;
${if (half) """
  ivec2 b = uOrigin + ivec2(gl_FragCoord.xy) * 2;
  ivec2 r = b + uRed;
  ivec2 bl = b + (1 - uRed);
  ivec2 g1 = b + ivec2(1 - uRed.x, uRed.y);
  ivec2 g2 = b + ivec2(uRed.x, 1 - uRed.y);
  ivec2 at = b;
  c = vec3(px(r), 0.5 * (px(g1) + px(g2)), px(bl));""" else """
  ivec2 at = uOrigin + ivec2(gl_FragCoord.xy);
  ivec2 q = (at & 1) ^ uRed;   // (0,0) red, (1,1) blue, others green
  float m = px(at);
  float n1 = px(at + ivec2(0, -1)), s1 = px(at + ivec2(0, 1)), w1 = px(at + ivec2(-1, 0)), e1 = px(at + ivec2(1, 0));
  float n2 = px(at + ivec2(0, -2)), s2 = px(at + ivec2(0, 2)), w2 = px(at + ivec2(-2, 0)), e2 = px(at + ivec2(2, 0));
  float diag = px(at + ivec2(-1, -1)) + px(at + ivec2(1, -1)) + px(at + ivec2(-1, 1)) + px(at + ivec2(1, 1));
  float cross1 = n1 + s1 + w1 + e1;
  float cross2 = n2 + s2 + w2 + e2;
  if (q.x == q.y) {
    float g = (4.0 * m + 2.0 * cross1 - cross2) / 8.0;
    float o = (6.0 * m + 2.0 * diag - 1.5 * cross2) / 8.0;
    c = q.x == 0 ? vec3(m, g, o) : vec3(o, g, m);
  } else {
    float hor = (5.0 * m + 4.0 * (w1 + e1) - diag - (w2 + e2) + 0.5 * (n2 + s2)) / 8.0;
    float ver = (5.0 * m + 4.0 * (n1 + s1) - diag - (n2 + s2) + 0.5 * (w2 + e2)) / 8.0;
    c = q.y == 0 ? vec3(hor, m, ver) : vec3(ver, m, hor);
  }"""}
  vec4 sh = texture(uShade, (vec2(at) + 0.5) / uRawSize);
  c *= vec3(sh.r * uGains.r, 0.5 * (sh.g * uGains.g + sh.b * uGains.b), sh.a * uGains.a);
  // Once one colour is full the others can't be trusted, so clip all three alike and stay neutral.
  c = min(c, vec3(1.0));
  c = uMatrix * c;
  oColor = vec4(clamp(halflogEncode(c * ${HalfLog.CLIP}), 0.0, 1.0), 1.0);
}
"""
}
