# Jak zrobić shader pack do RTCraft

[English](shaderpacks.md) · **Polski**

Wygląd RTCraft jest wbudowany: cienie z ray tracingu, globalne oświetlenie, woda, niebo, bloom i DLSS działają bez
żadnej paczki. Shader pack to paczka zasobów, która zmienia sposób rysowania tego wyglądu: ustawia wartości i może
podmienić kilka funkcji GLSL. Nie zastępuje samego ray tracingu, więc każda paczka dostaje za darmo cienie RT, GI,
odbicia i DLSS.

Shader packi Iris (format OptiFine) nie działają z RTCraft. Paczka RTCraft to zamiast tego mała paczka zasobów.

## Układ

```
MojaPaczka/                    (folder albo .zip w .minecraft/resourcepacks)
├── pack.mcmeta
└── assets/rtcraft/shaderpack/
    ├── settings.properties    wartości (wszystkie opcjonalne)
    ├── common.glsl            twoje funkcje pomocnicze (opcjonalnie)
    ├── grade.glsl             końcowy kolor każdego piksela (opcjonalnie)
    ├── sky.glsl               kolor nieba (opcjonalnie)
    ├── surface.glsl           oświetlone bloki (opcjonalnie)
    └── water.glsl             powierzchnia wody (opcjonalnie)
```

`pack.mcmeta` to zwykły plik paczki zasobów (`"min_format": 104, "max_format": 104` dla Minecrafta 26.4). Paczkę
włącza się w **Opcje → Paczki zasobów**. Przy kilku paczkach dany plik bierze się z najwyższej paczki, która go ma.
Gra kompiluje shadery RTCraft od nowa przy przeładowaniu zasobów (także **F3 + T**), co przydaje się przy edycji.

Mod ma wbudowaną przykładową paczkę: **Shader RTCraft: Ciepły film** na liście Paczek zasobów. Jej pliki są w jarze
moda w `resourcepacks/shader_warm_film/`. Skopiuj je na początek.

## settings.properties

```properties
# liczby stają się #define: saturation -> RT_SATURATION
saturation = 1.2
contrast = 0.3
# trzy liczby stają się vec3
shadowTint = 0.36, 0.42, 0.64
# czytane przez sam mod
bloom = 0.6
giStrength = 2.0
```

| Klucz | Domyślnie | Działanie |
|---|---|---|
| `exposure` | `1.0` | Mnożnik jasności przed korekcją kolorów |
| `saturation` | `1.14` | Nasycenie kolorów w końcowej korekcji |
| `contrast` | `0.22` | Kontrast (krzywa S) w końcowej korekcji (0 = brak) |
| `shadowTint` | `0.40, 0.46, 0.62` | Mnożnik koloru miejsc w cieniu słońca |
| `waterDeep` | `0.03, 0.12, 0.15` | Kolor głębokiej wody |
| `waterSunlit` | `0.03, 0.12, 0.11` | Dodatkowy kolor wody w słońcu |
| `waterAbsorption` | `1.1, 0.5, 0.42` | Jak szybko woda pochłania czerwony, zielony, niebieski na blok |
| `underwaterFog` | `0.08, 0.34, 0.36` | Kolor toni, gdy kamera jest pod wodą |
| `sunShafts` | `1.0` | Siła smug słońca w powietrzu (0 = brak) |
| `haze` | `0.12` | Perspektywa powietrzna: jak mocno daleki teren blaknie w jasnej mgiełce |
| `caustics` | `1.0` | Siła kaustyk pod wodą (0 = brak) |
| `caveDarkness` | `0.55` | O ile ciemniejsze są jaskinie i pomieszczenia pod dachem z dala od światła (0 = jak w vanilli) |
| `blockLight` | `1.0` | Siła kolorowej poświaty od pochodni, latarni i światła trzymanego w ręce |
| `indoorSun` | `1.3` | Jasność słońca wpadającego przez okna i otwory (0 = wyłączone) |
| `bloom` | `0.45` | Siła poświaty |
| `aoStrength` | `0.7` | Siła ambient occlusion z RT |
| `giStrength` | `1.6` | Siła odbitego światła (gdy Globalne oświetlenie jest włączone) |

Każdy inny klucz też staje się definicją (`myValue` → `#define RT_MY_VALUE <wartość>`), więc możesz dodać własne wartości i używać ich w GLSL.

## Haki

Każdy plik haka definiuje jedną funkcję. Gdy pliku nie ma, używana jest wbudowana funkcja. Kod działa wewnątrz
compute shaderów RTCraft (GLSL 4.60, Vulkan), więc masz dostęp do:

- `pc.info.xy`: rozmiar klatki w pikselach; `pc.sky.w`: czas w sekundach; `pc.sky.rgb`: kolor nieba z wanilii;
- `pc.light.xyz`: kierunek do słońca (w nocy do księżyca); `pc.params.x`: siła światła dnia 0..1;
- `pc.uw.x`: 1, gdy kamera jest pod wodą; `pc.uw.z`: noktowizja 0..1;
- `LUMA`, `sunColor()` i każdej wartości `RT_*` z ustawień.

**grade.glsl** (działa, gdy Filmowy wygląd jest włączony)

```glsl
vec3 rtGrade(vec3 c, ivec2 p) {
	// c: kolor klatki po bloomie, p: piksel
	c *= RT_EXPOSURE;
	vec2 uv = (vec2(p) + 0.5) / vec2(pc.info.xy) - 0.5;
	return clamp(c, 0.0, 1.0) * (1.0 - 0.45 * dot(uv, uv)); // winieta
}
```

**sky.glsl**

```glsl
vec3 rtSky(vec3 c, vec3 V) {
	// c: kolor nieba RTCraft, V: znormalizowany kierunek patrzenia
	return c;
}
```

**surface.glsl**

```glsl
vec3 rtSurface(vec3 c, vec3 P, vec3 n, float shadow, float ao, vec3 gi) {
	// c: kolor oświetlonego bloku, P: pozycja względem kamery, n: kierunek ściany,
	// shadow: 0 w słońcu .. 1 w cieniu, ao: 1 otwarte .. 0 zasłonięte, gi: kolor odbitego światła
	return c;
}
```

**water.glsl**

```glsl
vec3 rtWater(vec3 c, vec3 P) {
	// c: kolor wody (odbicie, załamanie, odblask), P: punkt powierzchni względem kamery
	return c;
}
```

**common.glsl** jest wstawiany przed hakami w każdym przebiegu: tam idą wspólne funkcje pomocnicze. Nadawaj im
unikalne nazwy (z prefiksem nazwy paczki), żeby nie gryzły się z funkcjami RTCraft.

## Błędy

Jeśli paczka się nie kompiluje, RTCraft zostaje przy wbudowanym wyglądzie i pokazuje pierwszy błąd na czacie; pełny
wynik kompilatora jest w `logs/latest.log`. Numery linii w błędach liczą się od początku pliku haka.
