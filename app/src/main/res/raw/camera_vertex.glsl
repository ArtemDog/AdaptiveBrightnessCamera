#version 300 es

// Per-vertex inputs: clip-space position and [0,1]^2 base texture coordinate
in vec2 aPosition;
in vec2 aTexCoord;

// Camera OES transform matrix provided by SurfaceTexture.getTransformMatrix().
// Handles sensor rotation, mirror flip, and sub-region cropping so the
// sampled image is always upright regardless of device orientation.
uniform mat4 uTransformMatrix;

out vec2 vTexCoord;

void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    // Transform base [0,1]^2 coords into the OES texture's actual sample space
    vTexCoord = (uTransformMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
