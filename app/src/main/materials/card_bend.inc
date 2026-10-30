// Shared by card.mat and card_edge.mat (vertex stage); each declares the parameters below.
//
// The mesh is one card in the XY plane, face towards +Z. A tight stack is the same mesh drawn thicker, and
// bending happens here from uniforms, so the vertex buffer never changes (scene-spec §21):
//   thickness   distance from face to back: one card, or a whole stack.
//   curl        xy: unit direction in the card plane pointing into the part that curls;
//               z: where along that direction the curl starts;
//               w: how far it curls, in radians; positive lifts towards the face, negative towards the back.
//   curlRadius  radius of the cylinder the card wraps round. Past the end of the arc the card carries on
//               straight, so a strong curl lifts an edge rather than rolling it up.
// The card is never stretched: distances along the surface are kept.

void bendCard(inout MaterialVertexInputs material) {
    highp vec3 p = getPosition().xyz;
    highp vec3 n;
    toTangentFrame(mesh_tangents, n);

    highp float z = sign(p.z) * materialParams.thickness * 0.5;
    highp vec2 d = materialParams.curl.xy;
    highp float line = materialParams.curl.z;
    highp float bend = materialParams.curl.w;
    highp float r = max(materialParams.curlRadius, 1e-4);

    // Position along d, measured from the start of the curl; the arc covers 0 .. r·|bend|.
    highp float s = dot(p.xy, d) - line;
    highp float a = clamp(s / r, 0.0, abs(bend));
    highp float phi = sign(bend) * a;
    highp float c = cos(phi);
    highp float sn = sin(phi);
    highp float straight = s - r * a;
    highp float u = line + r * sin(a) + straight * c - z * sn;
    highp float w = sign(bend) * r * (1.0 - cos(a)) + straight * sn + z * c;
    p.xy += (u - line - s) * d;
    p.z = w;

    // The normal turns with the paper about the curl's axis.
    highp float nu = dot(n.xy, d);
    highp vec2 across = n.xy - nu * d;
    n = vec3(across + (nu * c - n.z * sn) * d, nu * sn + n.z * c);

    material.worldPosition = getWorldFromModelMatrix() * vec4(p, 1.0);
    material.worldNormal = normalize(getWorldFromModelNormalMatrix() * n);
}
