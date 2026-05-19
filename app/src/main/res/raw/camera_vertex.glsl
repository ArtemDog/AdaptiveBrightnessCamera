#version 300 es

in vec2 aPosition;
in vec2 aTexCoord;

// Camera OES transform matrix — handles sensor rotation, mirror flip, sub-region crop.
uniform mat4 uTransformMatrix;

// Center-crop scale: one component > 1.0 expands the quad past the viewport edge
// so the rasterizer clips it, and UV interpolation naturally selects the central
// sub-region of the camera image.  Eliminates stretch on tall displays (e.g. S24+).
uniform vec2 uCropScale;

out vec2 vTexCoord;

void main() {
    // Expand the NDC quad in the over-wide dimension to achieve center-crop.
    gl_Position = vec4(aPosition * uCropScale, 0.0, 1.0);

    // Transform base [0,1]^2 coords into the OES texture's actual sample space.
    vTexCoord = (uTransformMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
