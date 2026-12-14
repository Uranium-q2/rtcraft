// Final colour of every pixel (runs when Cinematic Look is on).
// c: the frame colour after bloom, p: the pixel. pc.info.xy is the frame size.
vec3 rtGrade(vec3 c, ivec2 p) {
	c *= RT_EXPOSURE;
	float l = dot(c, LUMA);
	c = max(mix(vec3(l), c, RT_SATURATION), 0.0);
	// split toning: cool shadows, warm highlights
	c *= mix(vec3(0.94, 0.98, 1.07), vec3(1.07, 1.0, 0.9), smoothstep(0.05, 0.8, l));
	c = clamp(c, 0.0, 1.0);
	c = mix(c, c * c * (3.0 - 2.0 * c), RT_CONTRAST);
	// soft vignette
	vec2 uv = (vec2(p) + 0.5) / vec2(pc.info.xy) - 0.5;
	return c * (1.0 - 0.45 * dot(uv, uv));
}
