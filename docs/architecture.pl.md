# Architektura RTCraft

[English](architecture.md) · **Polski**

## Układ plików

Cały kod działa po stronie klienta i jest w `src/client/java/dev/rtcraft/client/`.

| Plik | Rola |
|---|---|
| `RTCraftClient.java` | Punkt wejścia. Rejestruje zdarzenia ładowania i rozładowania chunków oraz końca ticka. |
| `mixin/VulkanFeatureSetsMixin.java` | Dopisuje zestaw do ray tracingu do `VulkanFeatureSets.optionalFeatureSets()`. |
| `mixin/VulkanDeviceMixin.java` | Uruchamia się po utworzeniu `VulkanDevice` i przekazuje urządzenie do `RtContext`. |
| `mixin/ClientLevelMixin.java` | `ClientLevel.sendBlockUpdated` → oznacza sekcje RT do przebudowy. |
| `rt/RtFeatureSets.java` | Rozszerzenia i funkcje karty potrzebne do ray query. |
| `rt/RtContext.java` | Globalny stan RT: czy RT działa, instancja `WorldAccel`, wyłącznik awaryjny `fail()`. |
| `rt/RtSelfTest.java` | BLAS/TLAS z jednym trójkątem i promienie z shadera; uruchamiany raz przy tworzeniu urządzenia. |
| `rt/WorldAccel.java` | Struktura świata: zarządzanie BLAS-ami sekcji i TLAS przebudowywany co tick. |
| `rt/SectionMesher.java` | Siatka zajętości 18³ z obramowaniem → widoczne ściany bloków oraz niepełne bloki (we współrzędnych sekcji). |
| `rt/BlockGeometry.java` | Jak blok wygląda dla promieni, na podstawie jego modelu; kolory światła i szkła bloków z modów. |
| `rt/OtherShaders.java` | Wstrzymuje całą grafikę RTCraft, gdy działa shader pack Iris. |
| `rt/EntityAccel.java` | Moby, gracze i przedmioty dla promieni: BLAS i TLAS budowane co klatkę, atlas tekstur. |
| `mixin/SpriteContentsAccessor.java` | Odczyt pikseli tekstur bloków (wycięte dziury, kolory). |
| `rt/RtProbe.java` | Testowy shader, który wypuszcza jeden promień i odczytuje odległość trafienia. |
| `rt/GpuAlloc.java` | Alokator VMA z adresami buforów w pamięci GPU; bufory `DEVICE` / `UPLOAD` / `READBACK`. |
| `rt/VkMem.java` | Prosty pomocnik do buforów Vulkan (używany przez test na starcie) i `check()` dla `VkResult`. |
| `rt/ShaderCompiler.java` | GLSL → SPIR-V 1.4 przez bibliotekę shaderc dołączoną do Minecrafta. |
| `rt/RtShadows.java` | Przebieg cieni RT od słońca i księżyca na głównym obrazie. |
| `mixin/LevelRendererMixin.java` | Kopiuje kolor i głębię przed przezroczystym terenem; uruchamia przebiegi RT po grafie klatki świata. |
| `mixin/GameRendererMixin.java` | Przechwytuje macierz projekcji świata. |
| `DevCapture.java` | Pomocnik `runRtCapture`: zrzuty z RT, bez RT i diagnostyczne. |
| `rt/RtConfig.java` | Przełączniki gracza (grafika RT, woda RT), zapisywane w `config/rtcraft.properties`. |
| `mixin/VideoSettingsScreenMixin.java` | Dodaje sekcję RTCraft do Ustawień grafiki. |

## Podpięcie pod backend renderpearl

`com.mojang.renderpearl.backend.vulkan.VulkanBackend` wybiera kartę i tworzy `VkDevice` ze złożonego
`FeatureSet`: zestawów wymaganych i wszystkich opcjonalnych, które karta obsługuje. `FeatureSet`
przechowuje nazwy rozszerzeń i obiekty `VulkanFeature` (struktura funkcji + pole logiczne), a backend
sam łączy struktury w łańcuch `VkDeviceCreateInfo.pNext`. Wystarczy więc dopisać jeden opcjonalny
zestaw, żeby włączyć ray query; żaden kod tworzenia urządzenia nie jest podmieniany.

`VulkanDevice` udostępnia `vkDevice()`, `graphicsQueue()` (rekord `VulkanQueue`: `VkQueue` + numer
rodziny kolejek), `computeQueue()`, `transferQueue()` i `vma()`. LWJGL ładuje wskaźniki funkcji KHR
na podstawie `VkDeviceCreateInfo`, więc `vkDevice.getCapabilities()` widzi dodane przez nas rozszerzenia.

## Wątki i synchronizacja

- Wszystko działa na wątku klienta (w Minecrafcie to wątek renderowania). Tam przychodzą zdarzenia
  chunków, zmiany bloków i obsługa końca ticka, więc `WorldAccel` nie potrzebuje blokad.
- RTCraft nagrywa własny bufor poleceń i wysyła go do kolejki graficznej gry między jej własnymi
  wysyłkami, na tym samym wątku, więc kolejka nigdy nie jest używana równolegle.
- Jeden fence pilnuje jedynej paczki w toku. Jeśli karta nie skończyła poprzedniej paczki, tick jest
  pomijany: klient nigdy nie czeka na kartę.
- Stare BLAS-y są usuwane tylko wtedy, gdy żadna paczka nie jest w toku, więc karta nie może
  już z nich korzystać.

## Struktura świata

1. **Śledzenie zmian.** Załadowanie chunka oznacza do budowy wszystkie jego niepuste sekcje i 4 sąsiednie
   kolumny (mogą się zmienić ściany na styku). Rozładowanie chunka kolejkuje usunięcie. Zmiana bloku
   oznacza jego sekcję i sąsiada po każdej stronie, której blok dotyka. Przy zmianie świata cały stan
   jest czyszczony, a załadowane chunki wokół gracza są przeglądane od nowa.
2. **Zrzut danych.** Dla sekcji w zasięgu RT zajętość przez pełne nieprzezroczyste bloki i liście
   (`BlockGeometry.kind` = `CUBE`) jest kopiowana do siatki 18³: sekcja plus jedna warstwa bloków od 6 sąsiadów. Niezaładowani sąsiedzi liczą się
   jako pełni (bez ścian), przestrzeń nad światem jako powietrze.
3. **Trójkąty.** Każdy pełny blok dodaje ścianę z każdej strony, po której sąsiad jest pusty. Sekcje
   całkiem zakopane nie mają trójkątów i nie dostają BLAS-a. Bloki rodzaju `PART` (półbloki, schody, płoty,
   murki, drzwi, kraty, meble i maszyny z modów) dodają ściany swojego modelu, losowane tym samym ziarnem co
   w rendererze chunków, więc warianty się zgadzają. Wycięte tekstury są czytane z dokładnością 16 punktów na
   blok i do geometrii trafiają tylko ich nieprzezroczyste prostokąty. Bloki rysowane osobnym rendererem dodają
   pudełka swojego obrysu. Żaden blok nie jest wpisany z nazwy, więc bloki z innych modów działają tak samo.
   Przeładowanie zasobów przebudowuje wszystkie sekcje, bo modele mogły się zmienić.
4. **Budowa BLAS.** Wierzchołki i indeksy trafiają do buforów wysyłkowych, mod pyta o rozmiary,
   przydziela pamięć i nagrywa wszystkie budowy z danego ticka w jednym buforze poleceń ze wspólnym
   buforem roboczym. Limit na tick to 3 ms pracy albo 64 sekcje, od najbliższych.
5. **Budowa TLAS.** W każdym ticku, w którym coś się zmieniło, każda sekcja dostaje instancję
   z przesunięciem `początek sekcji − początek TLAS`, gdzie początek TLAS to narożnik sekcji gracza.
   Małe współrzędne zachowują precyzję liczb zmiennoprzecinkowych.
6. **Zwalnianie.** Co 2 sekundy sekcje dalsze niż zasięg + 2 chunki są usuwane i ponownie oznaczane
   do budowy na wypadek powrotu gracza.

## Diagnostyka

- `RT self-test PASSED/FAILED` pojawia się raz przy starcie.
- `RT world: N sections, T triangles, M MB GPU, D dirty | probe down: GPU t=… CPU t=… -> MATCH`
  pojawia się co 5 sekund w świecie.
- Każdy wyjątek w kodzie RT wywołuje `RtContext.fail()`, który zapisuje błąd w logu i wyłącza RT
  do końca sesji, a gra działa dalej.
- `./gradlew runRtTest` wchodzi od razu do `run/saves/rt-test`. Wrzuć tam dowolny świat do testów.

## Cienie z ray tracingu (etap 3)

`LevelRendererMixin` wywołuje `RtShadows.render()` zaraz po tym, jak `LevelRenderer.render` wykona swój graf
klatki, więc główny obraz zawiera gotowy świat (niebo, teren, moby, przezroczyste elementy), ale jeszcze nie
rękę i interfejs. `GameRendererMixin` przechwytuje dokładną macierz projekcji świata, razem z bujaniem kamery.

1. **Wejście.** Kolor (RGBA8) i głębia (D32, odwrócona: 0 to daleko) głównego obrazu to obiekty
   `VulkanGpuTexture`, które renderpearl trzyma w układzie `VK_IMAGE_LAYOUT_GENERAL`. Można je próbkować
   i kopiować, ale nie zapisywać z shadera, więc przebieg czyta je przez samplery i pisze do własnego obrazu.
2. **Kolejność poleceń.** Przebieg nagrywa tymczasowy bufor poleceń z `VulkanCommandEncoder` gry i oddaje go
   przez `execute()`, więc wykonuje się w kolejności, wewnątrz wysyłki klatki samej gry. Globalne bariery
   pamięci przed i po porządkują go względem pracy gry i budowy TLAS w ticku.
3. **Shader.** Dla każdego piksela: pozycja w świecie z głębi i odwrotnej macierzy widoku i projekcji,
   kierunek powierzchni z głębi sąsiadów (dociągany do osi bloków, gdy jest blisko), potem `shadowRays`
   promieni w stożku wokół kierunku światła (słońce, a w nocy księżyc, tak jak w `SkyRenderer`). Tylne
   ściany też strzelają promieniami, więc pełny blok zacienia swoją drugą stronę, a trawa, której
   nie ma w TLAS, zostaje oświetlona. Moby biorą normalną swojego modelu z krótkiego promienia w TLAS mobów.
4. **Ekspozycja na niebo.** `WorldAccel` trzyma mapę wysokości najwyższego bloku „dachu” w każdej kolumnie
   (liście pomijane). Piksele kilka bloków pod nią nie dostają cienia od słońca: oświetlenie nieba w vanilla
   już je przyciemnia, a światła pochodni słońce nie może zasłaniać.
5. **Wynik.** Kolor w cieniu jest mnożony przez chłodny odcień, kolor w słońcu przez lekko ciepły, potem
   obraz roboczy jest kopiowany z powrotem do głównego obrazu.
6. **Czas życia obiektów.** Zestawy deskryptorów, podmienione obrazy, usunięte BLAS-y i stare bufory TLAS są
   niszczone przez `queueForDestroy` enkodera gry, czyli dopiero po zakończeniu każdej klatki, która mogła
   ich jeszcze używać.

## Woda z RT

Przebieg resolve dostaje głębię powierzchni za wodą (patrz *Widok przez szkło i wodę*), więc na pikselach wody zna
jej dno. Bufor mapy wysokości ma drugą
warstwę z wysokością powierzchni wody w każdej kolumnie. Jeśli punkt z głębi leży pod tą powierzchnią,
promień widoku jest przecinany z płaszczyzną wody. W tym punkcie przebieg resolve liczy normalną z sześciu
ruchomych fal (spokojniejszych w oddali), wysyła promień odbicia przez TLAS (do 160 bloków) i bierze kolor
trafienia z ekranu, gdy jest widoczny, a w przeciwnym razie przyciemniony kolor przechodzący w niebo.
Odbicie jest mieszane według przybliżenia Fresnela (Schlick), a tam, gdzie woda nie jest w cieniu,
dochodzi odblask słońca. Efekt wygasa przy granicy obszaru RT.

## Widok przez szkło i wodę

Przezroczysty teren (witraże, woda widziana od spodu) zapisuje głębię. Oświetlanie szyby zamiast widoku za nią
nakładało jej własny cień, AO i szum na wszystko, co przez nią widać, więc kolejność jest taka:

1. `LevelRendererMixin` dzieli przebieg renderowania świata tuż przed przezroczystym terenem, a `RtShadows` kopiuje
   nieprzezroczysty kolor i głębię. Przy wyłączonych przebiegach RT kopii nie ma.
2. Przebieg SURFACE działa pierwszy i dla każdego piksela wybiera powierzchnię do oświetlenia: tę za szkłem lub wodą
   albo przednią, gdy warstwa jest prawie nieprzezroczysta. Zapisuje `surfDepth`, `surfColor` i `motionDepth`.
3. TRACE, rozmycia i RESOLVE oświetlają tę powierzchnię. Potem `addLayer` w RESOLVE nakłada szkło z powrotem:
   przezroczystość warstwy jest szacowana z koloru z nią i bez niej (`layerAlpha`).
4. Wektory ruchu dla DLSS używają `motionDepth`, więc widok za czystym szkłem porusza się poprawnie. Przy włączonym
   DLSS szum promieni zmienia się co klatkę; stały wzór DLSS odtwarzałby jako kropki.
5. `glassReflect` szuka najbliższej szyby na promieniu widzenia w BLAS-ach szkła (także zwykłego, z białym kolorem),
   a potem wypuszcza promień odbity. Wynik jest mieszany zależnie od kąta: słabo na wprost, mocno pod ostrym kątem.

Mapa wysokości trzyma dwie powierzchnie wody na kolumnę, więc morze pod zawieszonym basenem nadal jest cieniowane jak
woda. Poza obszarem RT `farWater` przedłuża poziom wody znaleziony na jego brzegu.

`blockReflect` ustala kolor tego, w co trafił promień odbity: z ekranu, gdy widać to miejsce i tę stronę bloku (razem z
cieniem RT), a w innym przypadku z atlasu bloków. Każda ściana nieprzezroczystej siatki ma do tego trzy słowa
(`WorldAccel.faceMaterials`): materiał i kierunek, miejsce w atlasie, barwę i poziom światła. Trafione miejsce oświetla
niebo, słońce (z promieniem cienia) i świecące bloki.

Lód ma własny bit w danych szkła: `glassReflect` daje mu mocniejsze, lekko nierówne odbicie i usuwa większość
niebieskiego koloru.

## Moby i gracze

1. `LevelRendererMixin` wywołuje `captureEntities`, zanim gra wyśle własne elementy do narysowania. `EntityAccel`
   wysyła wszystkie istoty w promieniu 48 bloków (najwyżej 64, także lokalnego gracza i te poza ekranem) do
   `SubmitNodeCollector`, który zachowuje ściany modeli, zbroi i przedmiotów. Działa to też dla mobów z modów; renderer,
   który zgłosi błąd, jest pomijany i raz wpisywany do logu.
2. Ściany z rogami tekstury, barwą, światłem i normalną trafiają do bufora. Co klatkę powstaje z nich jeden BLAS w
   osobnym TLAS, więc TLAS świata nadal wystarczy przebudować raz na tick.
3. Tekstury mobów są kopiowane na karcie do atlasu 2048², używanego do wyciętych dziur i kolorów w odbiciach.
   `TextureResourcesMixin` dodaje możliwość kopiowania teksturom wczytanym z obrazów.
4. `entBlocked` sprawdzają promienie słońca, AO, świecących bloków i światła w ręce. Światło w ręce pomija lokalnego
   gracza. `entReflect` dodaje moby do odbić w wodzie, szkle i lodzie: kolor z ekranu, gdy to miejsce widać, a w innym
   przypadku teksturę w panującym tam świetle.
5. W widoku z pierwszej osoby ciało gracza ma osobną flagę: rzuca cień od słońca i odbija się, ale nie zaciemnia ziemi
   pod sobą (AO), bo tego ciała nikt nie widzi.
6. `SubmitNodeCollectionMixin` usuwa okrągły cień gry pod mobami, gdy działają te cienie.

## Wygląd (etap 4)

- **AO:** przebieg trace wysyła też krótkie promienie (2,5 bloku) z powierzchni bloków; wynik jest rozmywany
  razem z cieniami i przyciemnia kąty oraz miejsca pod nawisami.
- **Szklana woda:** dno jest zbierane z małego koła wokół punktu przesuniętego przez fale (znikają paski
  tekstury wody z vanilli), część niebieskiej warstwy vanilli jest cofana, potem dochodzi pochłanianie zależne
  od głębokości, odbicia Fresnela i odblask słońca.
- **Własne niebo:** piksele nieba są zastępowane niebem proceduralnym (gradient z kolorami wschodu i zachodu,
  okrągłe słońce i księżyc, migające gwiazdy, chmury z szumu fbm na wysokości Y 270). Chmury vanilli są
  wyłączane przez `LevelRenderer.shouldRenderClouds`, a daleki teren przechodzi w nowy horyzont.
- **Światła z bloków:** świecące bloki (pochodnie, latarnie, jasnogłaz, lawa...) są zbierane przy budowaniu
  sekcji. `WorldAccel` trzyma siatkę komórek 8x8x8 bloków wokół gracza; każda zna do 8 świateł, które do niej
  sięgają. Tam, gdzie nie dochodzi słońce, przebieg resolve wysyła promienie cienia do maks. 4 z nich,
  przyciemnia zasłonięte światło i barwi widoczne kolorem źródła (ogień dusz na niebiesko, redstone na czerwono...).
- **Filmowy wygląd:** bloom w ćwiartce rozdzielczości (jasne miejsca + rozmycie Gaussa), ciepła łuna wokół
  słońca na dalekim terenie i końcowa korekta kolorów (nasycenie, łagodna krzywa S).

## Skala renderowania

`GameRendererMixin` na czas `renderLevel()` podmienia `GameRenderer.mainRenderTarget` na mniejszy `MainTarget`.
Wszystko, co tworzy graf klatki świata, bierze rozmiar z tego celu, więc teren, moby, przezroczystość,
przebiegi RT i ręka liczą się w niższej rozdzielczości. Potem `RtUpscale` skaluje kolor do prawdziwego
głównego celu (bikubiczny Catmull-Rom na 9 próbkach + wyostrzanie zależne od kontrastu), a interfejs rysuje się
w pełnej rozdzielczości. Gdy działają efekty post (podgląd z oczu moba), świat renderuje się natywnie. 

## DLSS

Gdy gracz wybierze tryb DLSS, NVIDIA DLSS Super Resolution zastępuje wbudowany skaler:

- **Natywny most:** `native/dlss/rtcraft_dlss.cpp` to małe API w C nad NGX dla Vulkana, statycznie linkowane z
  `nvsdk_ngx_s.lib`. Java wywołuje je przez FFM (`Dlss.java`), bez JNI. `native/dlss/build.cmd` (albo
  `gradlew buildDlss`) wymaga MSVC, Windows SDK, Vulkan-Headers i DLSS SDK, które leży poza repozytorium (licencja
  nie pozwala publikować go w źródłach). Obie biblioteki DLL trafiają do `build/native`, są pakowane do jara w
  `natives/windows-x64` i rozpakowywane w czasie gry do `.minecraft/rtcraft/natives`. Jar zbudowany bez nich po
  prostu nie ma opcji DLSS.
- **Rozszerzenia urządzenia:** NGX podaje potrzebne rozszerzenia; dodajemy je jako opcjonalny FeatureSet, więc gra
  włącza je tylko, gdy karta je obsługuje. NGX startuje zaraz po utworzeniu urządzenia i jest zamykany przed jego
  zniszczeniem.
- **Co klatkę:** rozmiar renderowania pochodzi z optymalnych ustawień NGX dla trybu. Projekcja świata dostaje
  przesunięcie podpikselowe z ciągu Haltona (2, 3). Po narysowaniu świata przebieg obliczeniowy zapisuje wektory
  ruchu kamery z głębi w niskiej rozdzielczości (reprojekcja macierzami bez przesunięcia z tej i poprzedniej
  klatki; ręka jest traktowana jako nieruchoma). Potem DLSS dostaje kolor, odwróconą głębię i wektory ruchu,
  zapisuje obraz w pełnej rozdzielczości, a ten jest kopiowany do głównego celu przed rysowaniem interfejsu.
  Historia jest zerowana po teleportacji i zmianie rozmiaru. Każdy błąd NGX wyłącza DLSS do końca sesji i wraca do
  wbudowanego skalera.

## Wbudowane paczki

`RtPacks` rejestruje przez `ResourceLoader.registerBuiltinPack` z Fabric API paczki zasobów zapisane w jarze
(`src/client/resources/resourcepacks`). Domyślnie włączone:

- `smooth_font`, `smooth_font_round`, `smooth_font_lato` podmieniają `minecraft:font/default` na czcionkę TrueType
  (Fira Sans Medium, Varela Round, Lato Bold; z nadpróbkowaniem) przed waniliowymi czcionkami bitmapowymi, które
  zostają jako zapas dla brakujących znaków. Opcja Czcionka trzyma wybraną dokładnie jedną z nich (albo żadną).
- `clear_water` podmienia tekstury wody na jednolitą jasnoszarą o przezroczystości 0.35. To usuwa wzór pasków
  wszędzie, a shader wody RT odejmuje dokładnie tę znaną warstwę (zabarwioną domyślnym kolorem wody), zanim
  doda własne pochłanianie, odbicia i odblaski. Przełącznik Woda RT włącza i wyłącza tę paczkę razem z sobą.
- `clear_glass` podmienia tekstury szkła (zwykłe, witraże, przyciemniane) na jednolity odcień z cienką krawędzią.
  Białe smugi tekstury z wanilii to pojedyncze piksele, które na tle widoku wyglądają jak kropki.

## Pod wodą

Gdy kamera jest w wodzie (`CameraRenderState.fogType`), Java znajduje powierzchnię nad nią i przekazuje ją razem z
flagą noktowizji (noktowizja albo moc przewodnika pod wodą). RESOLVE przyciemnia każdy piksel według głębokości pod
powierzchnią, wtapia widok w zielono-turkusową toń i robi 16 kroków wzdłuż promienia widzenia (start przesunięty szumem IGN, czyli równym ditheringiem zamiast
losowych kropek); z każdego kroku leci
ray query do słońca aż do powierzchni, a oświetlone kroki dodają światło modulowane ruchomym szumem w miejscu, gdzie
promień słońca wychodzi z wody, co daje przesuwające się smugi światła. `WaterFogEnvironmentMixin` odsuwa daleko
gęstą niebieską mgłę wanilii, gdy działa woda RT, a `WaterFluidMixin` pomija drobne ciemne cząsteczki `underwater`
z wanilii, które ta mgła dawniej zasłaniała.

## Globalne oświetlenie

TRACE wypuszcza z każdej ściany bloku 2 promienie z rozkładem kosinusowym (24 bloki). W punkcie trafienia kierunek
ściany pochodzi ze słowa danych tej ściany (oś i flagi, zapisane przy budowaniu siatki), promień cienia sprawdza, czy słońce dociera do tej ściany, a jej kolor
jest brany z ekranu, gdy punkt trafienia jest tam widoczny (rzut odwrotnością `invViewProj` i porównanie z buforem
głębi), a w przeciwnym razie przyjmowany jest neutralny kolor. Odbite światło trafia do `aoImg.gba`. RESOLVE filtruje
je tymi samymi wagami z poszanowaniem krawędzi co AO, plus drugim, szerszym pierścieniem próbek (co 3 piksele),
i dodaje `kolor × GI`, najmocniej tam, gdzie piksel nie dostaje bezpośredniego słońca. Wyłącznik: `RtConfig.gi`;
siła: `-Drtcraft.giStrength` albo `giStrength` w shader packu. Widok diagnostyczny 6.

## Shader packi RTCraft

`RtShaderPack` rejestruje słuchacza przeładowania zasobów klienta. Przy każdym przeładowaniu czyta
`assets/rtcraft/shaderpack/` z aktywnych paczek zasobów (wygrywa plik z najwyższej paczki): `settings.properties`
i pliki haków `common.glsl`, `grade.glsl`, `sky.glsl`, `surface.glsl`, `water.glsl`. Gdy wynik się zmieni, rośnie
licznik generacji; `RtShadows.render` to zauważa, kompiluje od nowa wszystkie osiem przebiegów (ok. 150–600 ms, raz),
czeka na kartę i podmienia potoki. W źródle każdego przebiegu na końcu COMMON jest znacznik, zastępowany przez:

1. `#define` z paczki (`saturation` → `RT_SATURATION`, `r, g, b` → `vec3`) oraz `RT_HAS_<HAK>` dla każdego pliku haka;
2. `PACK_DEFAULTS`: wbudowane wartości w `#ifndef`;
3. pliki GLSL paczki;
4. `PACK_DEFAULT_HOOKS`: wbudowane funkcje haków w `#ifndef RT_HAS_<HAK>`.

Jeśli paczka się nie kompiluje, `RtShaderPack.reject` zapisuje błąd w logu, pokazuje go na czacie, a kompilowany
jest wbudowany wygląd. Kilka ustawień (`bloom`, `aoStrength`, `giStrength`) czyta Java i przekazuje w push
constants. Format dla twórców paczek opisuje [shaderpacks.pl.md](shaderpacks.pl.md); `resourcepacks/shader_warm_film`
to wbudowany przykład.

## Obejście JIT

Kompilator C2 w JDK 25 wywraca się, gdy rekompiluje `GameRenderer.renderLevel` z naszymi hakami (widziane przy
zamykaniu z włączonym DLSS). `JitWorkaround` przy starcie dodaje dyrektywę kompilatora, która wyłącza z C2 tylko tę
jedną metodę; `-Drtcraft.noJitWorkaround=true` pomija obejście.

## Ustawienia

`RtConfig` przechowuje przełączniki gracza (`enabled`, `water`, `cinematic`, `sky`, `gi`, `renderScale`, `dlss`)
i zapisuje je w `config/rtcraft.properties`. `mixin/VideoSettingsScreenMixin.java` dodaje sekcję „RTCraft” z nimi
na dole ekranu Ustawień grafiki.

## Dalej

- Akumulacja w czasie (historia z reprojekcją) dla GI, AO i smug pod wodą: mniej promieni przy tej samej gładkości.
- Budowanie sekcji w osobnym wątku; mapy PBR na niepełnych blokach.
