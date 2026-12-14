// Colour of the custom sky. c: RTCraft's sky colour, V: view direction (camera-relative, normalised).
vec3 rtSky(vec3 c, vec3 V) {
	// a slightly warmer, softer sky towards the horizon
	float horizon = 1.0 - clamp(V.y * 3.0, 0.0, 1.0);
	return mix(c, c * vec3(1.08, 0.98, 0.9), 0.5 * horizon);
}
