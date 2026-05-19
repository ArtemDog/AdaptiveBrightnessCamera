#version 300 es

// GL_OES_EGL_image_external_essl3: lets us sample the camera OES texture in
// GLSL ES 3.00. The GPU driver handles YUV→sRGB conversion transparently.
#extension GL_OES_EGL_image_external_essl3 : require

precision mediump float;

// Camera stream bound to texture unit 0
uniform samplerExternalOES uTexture;

// EMA-smoothed brightness gain computed by AdaptiveBrightnessController.
// Values > 1.0 lift dark scenes; values < 1.0 compress over-exposed scenes.
uniform float uBrightnessGain;

in vec2 vTexCoord;
out vec4 fragColor;

// ─── Reinhard global tone-mapping ────────────────────────────────────────────
// Scales the signal by `exposure`, then maps [0,∞) → [0,1) so highlights are
// never clipped. Perceptually this mimics a camera's auto-exposure curve:
//
//   dark frame  (exposure >> 1): shadows rise, midtones brighten, no blow-out
//   bright frame (exposure < 1): highlights compress smoothly down
//
// Reference: Reinhard et al., "Photographic Tone Reproduction for Digital
//            Images", SIGGRAPH 2002.
vec3 reinhardTonemap(vec3 linearColor, float exposure) {
    vec3 scaled = linearColor * exposure;
    return scaled / (vec3(1.0) + scaled);
}

void main() {
    vec4 src = texture(uTexture, vTexCoord);

    // Apply adaptive gain + Reinhard compression in one pass — no intermediate
    // buffer, so this entire pipeline runs in a single fragment shader invocation.
    fragColor = vec4(reinhardTonemap(src.rgb, uBrightnessGain), 1.0);
}
