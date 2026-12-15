# RTCraft

[English](README.md) · **Polski** · [Architektura](docs/architecture.pl.md)

Eksperymentalny **sprzętowy ray tracing** dla Minecraft: Java Edition 26.4 (Fabric).

Minecraft 26.4 ma nowy backend graficzny Vulkan (`com.mojang.renderpearl`). RTCraft podpina się pod
niego, włącza rozszerzenia Vulkan do ray tracingu na urządzeniu, które tworzy sama gra, i używa rdzeni
RT karty graficznej (`VK_KHR_acceleration_structure` + `VK_KHR_ray_query`) wewnątrz gry.

Działa tylko po stronie klienta. Na serwerach działa jak każdy inny mod graficzny.

> **Stan:** wczesna faza, ale to już pełny wbudowany shader: cienie, ambient occlusion i globalne
> oświetlenie (jedno odbicie) liczone ray tracingiem, kolorowe światło pochodni, latarni i innych świecących
> bloków (także tego trzymanego w ręce), ciemne jaskinie, promienie słońca, woda jak lustro, smugi światła pod
> wodą, witraże barwiące światło słońca, własne niebo z fazami księżyca, materiały LabPBR z resource packów,
> mokre powierzchnie w deszczu, bloom i DLSS (sprawdzone na RTX 5070). Ray tracing obejmuje też moby,
> graczy i bloki z innych modów. Nie trzeba shader packa ani Iris. Plan prac jest niżej.

## Jak to działa

1. **Włączenie RT w karcie.** Minecraft ma listę opcjonalnych zestawów rozszerzeń Vulkan, które
   włącza, jeśli karta je obsługuje. Mixin dopisuje do niej zestaw do ray tracingu
   (`VK_KHR_acceleration_structure`, `VK_KHR_ray_query`, `VK_KHR_deferred_host_operations`,
   `bufferDeviceAddress`). Na kartach bez RT gra po prostu go pomija i działa bez zmian.
2. **Test na starcie.** Zaraz po uruchomieniu karty mod buduje strukturę z jednym trójkątem, a shader
   wypuszcza w nią dwa promienie. Jeśli oba wyniki nie zgadzają się z oczekiwanymi, RT zostaje wyłączony.
3. **Struktura świata.** Każda sekcja 16×16×16 bloków wokół gracza jest zamieniana na trójkąty i dostaje
   własny BLAS. Pełne bloki i liście dają swoje widoczne ściany, a półbloki, schody, płoty, drzwi i inne
   niepełne bloki kształt swojego modelu, z otwartymi dziurami tam, gdzie tekstura jest wycięta. TLAS jest
   przebudowywany co tick, względem sekcji gracza, więc zachowuje pełną precyzję także daleko od środka
   świata. Zmiana bloku przebudowuje tylko jego sekcję. Geometria pochodzi z samego świata, a nie
   z renderera, więc działa tak samo z grafiką vanilla i z Sodium.
4. **Cienie.** Zaraz po narysowaniu świata shader obliczeniowy odtwarza z bufora głębi pozycję każdego
   piksela w świecie, wylicza kierunek jego powierzchni i wypuszcza kilka promieni w obrębie tarczy słońca.
   Powierzchnie w cieniu stają się ciemniejsze i chłodniejsze, oświetlone lekko cieplejsze. Piksele pod
   dachem (jaskinie, domy) zostają z oświetleniem vanilla, więc słońce nigdy nie przyciemnia miejsc
   oświetlonych pochodniami. W nocy księżyc rzuca słabe cienie. Przy włączonym shader packu Iris przebieg
   jest pomijany.
5. **Szkło i woda.** Obraz jest kopiowany przed narysowaniem przezroczystych bloków, więc światło, cienie i GI
   liczą się dla tego, co jest *za* szybą albo powierzchnią wody, a szkło jest potem nakładane z powrotem, razem z
   odbiciem otoczenia liczonym ray tracingiem. Lód odbija prawie tak mocno jak woda. To, co
   jest poza ekranem, też się odbija: z własną teksturą, słońcem, cieniami i światłem lamp.
6. **Moby i gracze.** W każdej klatce istoty w promieniu 48 bloków, razem z twoją postacią, są zamieniane na
   trójkąty wraz ze zbroją i trzymanymi przedmiotami. Rzucają cień od słońca, księżyca i świecących bloków, a w
   szkle, lodzie i wodzie widać je także wtedy, gdy są poza ekranem.
7. **Sonda.** Co 5 sekund shader testowy wypuszcza promień z oczu gracza prosto w dół i porównuje
   odległość z karty z wynikiem liczonym na procesorze (w logu `MATCH` / `MISMATCH`).

Pamięcią karty zarządza własny alokator VMA moda (z adresami buforów w pamięci GPU), oddzielny od
alokatora gry. Cała praca na karcie odbywa się na wątku klienta, a naraz jest w toku najwyżej jedna
paczka poleceń, więc gra nigdy nie czeka na ray tracing.

## Plan prac

| Etap | Cel | Stan |
|---|---|---|
| 0 | Rozpoznanie backendu Vulkan `renderpearl` (tworzenie urządzenia, kolejki, bufory, przebiegi renderowania) | zrobione |
| 1 | Włączenie rozszerzeń RT na urządzeniu gry + test na starcie | zrobione (154 ms, RTX 5070) |
| 2 | BLAS na sekcję z bloków świata + TLAS co tick | zrobione (2028 sekcji, 1,6 mln trójkątów, 102 MB, sonda zgodna 4/4) |
| 3 | Cienie RT od słońca i księżyca z miękkim półcieniem, z liśćmi, jaskinie zostają z oświetleniem vanilla | zrobione |
| 4 | Wbudowany wygląd: woda z RT (fale, odbicia jak w lustrze, Fresnel, odblask słońca, głębia), ambient occlusion z RT, własne niebo, bloom, korekcja kolorów, kolorowe światło pochodni z cieniami RT | zrobione |
| 5 | Globalne oświetlenie z jednym odbiciem: światło słońca odbite od pobliskich bloków, w ich kolorze | zrobione (2 promienie na piksel + odszumianie przestrzenne z poszanowaniem krawędzi) |
| 6 | DLSS Super Resolution i skala renderowania | zrobione |
| 7 | Shader packi RTCraft: paczki zasobów zmieniające wbudowany wygląd (wartości + haki GLSL), kompilowane przy przeładowaniu | zrobione |
| 8 | Oświetlenie jak w renderach path tracing: własny kolor światła każdego bloku (pochodnia, dusza, miedź, redstone, ametyst, sculk, froglighty...), światło z przedmiotu w ręce z cieniami RT, ciemne jaskinie i wnętrza, wolumetryczne promienie słońca, słońce wpadające przez okna do wnętrz, kolorowe światło przez witraże, księżyc z fazami, słabe cienie od księżyca | zrobione |
| 9 | Materiały LabPBR z resource packów: mapy normalnych, gładkość/metal, świecenie, odbicia nieba i odblaski od słońca, pochodni i światła w ręce; mokre, błyszczące powierzchnie w deszczu | zrobione (pełne bloki) |
| 9b | Niepełne bloki (półbloki, schody, płoty, murki, drzwi, kraty, skrzynie) i bloki z innych modów w geometrii RT; czysty widok przez szkło i pod wodą | zrobione |
| 9c | Miękka łuna wokół słońca w dzień i smugi światła zza drzew i budynków, które je zasłaniają; odbicia rzeczy spoza ekranu z teksturą i światłem | zrobione |
| 9d | Moby i gracze (także twoja postać) w RT: cienie oraz odbicia w szkle, lodzie i wodzie, także spoza ekranu | zrobione |
| 10 | Akumulacja w czasie dla GI i promieni pod wodą, budowanie sekcji w osobnym wątku | w planach |

RTCraft ma sam być shaderem, więc integracja z shader packami Iris nie jest planowana; zamiast tego ma własne
shader packi (niżej). Gdy shader pack Iris jest włączony, grafika RTCraft sama się
wyłącza (ray tracing, niebo, woda, mgła, DLSS, skala renderowania, czysta woda i czyste szkło) i wraca po jego
wyłączeniu.

Obecne ograniczenia geometrii:

- Cienkie rzeczy bez bryły (pochodnie, rośliny, tory) nie rzucają cienia, podobnie jak cząsteczki i spadające bloki.
- Moby dalej niż 48 bloków nie rzucają cienia, a światło odbite (GI) nie uwzględnia mobów.
- Bloki rysowane osobnym rendererem (skrzynie, część maszyn z modów) są liczone jako pudełka swojego obrysu.
- Zamiana sekcji na trójkąty działa na wątku klienta z limitem 3 ms na tick. Powinna trafić do osobnego wątku.
- Zasięg RT to 8 chunków (`-Drtcraft.radius=<chunki>`).

## Wymagania

- Minecraft: Java Edition **26.4** z backendem Vulkan
- Fabric Loader ≥ 0.20.1, Fabric API
- Karta i sterownik z obsługą ray query w Vulkanie (NVIDIA RTX 20 lub nowsze, AMD RX 6000 lub nowsze,
  Intel Arc)

## Opcje

W grze: **Opcje → Ustawienia grafiki → RTCraft (ray tracing)** ma jeden przycisk **Shadery**, który ustawia,
jak zaawansowana jest grafika:

| Shadery | Co dostajesz |
|---|---|
| Wył. | Wygląd wanilii (DLSS i Skala renderowania nadal działają) |
| Niskie | Cienie RT od słońca i księżyca, ambient occlusion z RT, kolorowe światło pochodni, woda RT, własne niebo (kolorowe niebo, okrągłe słońce i księżyc, gwiazdy, miękkie chmury) |
| Średnie | + globalne oświetlenie (światło słońca odbite od pobliskich bloków, w ich kolorze) i filmowy wygląd (bloom, żywsze kolory, ciepła łuna wokół słońca) |
| Wysokie (domyślnie) | To samo, więcej promieni na piksel: gładsze cienie, AO, GI i światło pod wodą |
| Ultra | Najwięcej promieni na piksel |

Obok jest suwak **Skala renderowania**: świat rysuje się w niższej rozdzielczości i jest wyostrzany do rozmiaru okna,
interfejs zostaje ostry. Na RTX 5070 w 1920x1080 ze wszystkimi efektami RT: 585 FPS przy 100%, 944 FPS przy 67%,
1262 FPS przy 50%. Na kartach NVIDIA RTX jest też przycisk **DLSS** (Wył., Jakość, Zbalansowany, Wydajność,
Ultra wyd.): DLSS Super Resolution rysuje świat w niższej rozdzielczości i odtwarza ostry, wygładzony obraz w pełnej
rozdzielczości, który wygląda dużo lepiej niż sama Skala renderowania przy podobnej prędkości. Gdy DLSS jest
włączone, rozmiar renderowania wynika z jego trybu, a suwak jest pomijany. **Czcionka** zamienia kwadratową
pikselową czcionkę na gładką, wygładzaną: Fira Sans, Varela Round albo Lato (wszystkie na licencji SIL Open Font
License 1.1), albo Wył. dla klasycznej. Z włączonymi shaderami woda ma głębię (w kilka bloków przechodzi w zielony turkus),
lustrzane odbicia liczone promieniami i jasny odblask słońca; pod wodą obraz ciemnieje z głębokością, a słońce
świeci przez fale smugami światła liczonymi ray tracingiem (noktowizja i moc przewodnika nadal rozjaśniają jak w
wanilii). Wszystko zapisuje się w
`config/rtcraft.properties`; Gładki tekst, czysta tekstura wody używana przez shadery i **Czyste szkło**
(szkło bez białych smug, które z daleka wyglądają jak kropki) to wbudowane paczki zasobów, więc widać je też (i można
przełączać) w ekranie Paczek zasobów.

Zaawansowane ustawienia to flagi JVM:

| Flaga JVM | Działanie |
|---|---|
| `-Drtcraft.disable=true` | Nigdy nie włączaj ray tracingu |
| `-Drtcraft.radius=8` | Zasięg RT wokół gracza, w chunkach |
| `-Drtcraft.noShadows=true` | Wyłącza cienie |
| `-Drtcraft.shadowRays=6` | Liczba promieni cienia na piksel, nadpisuje Jakość RT (więcej = gładszy półcień) |
| `-Drtcraft.shadowStrength=1.0` | Jak ciemne są cienie (0 = brak) |
| `-Drtcraft.shadowSoftness=0.035` | Wielkość źródła światła (szerokość półcienia) |
| `-Drtcraft.tint=1.0` | Ciepło-zimna korekta kolorów w świetle i w cieniu (0 = brak) |
| `-Drtcraft.aoStrength=0.7` | Siła cieniowania kątów (AO) z RT (0 = wyłączone) |
| `-Drtcraft.aoRays=3` | Liczba promieni AO na piksel, nadpisuje Jakość RT |
| `-Drtcraft.bloom=0.45` | Siła poświaty (bloom) |
| `-Drtcraft.lightShadows=1.0` | Siła cieni od pochodni i innych świecących bloków (0 = brak) |
| `-Drtcraft.giStrength=1.6` | Siła odbitego światła, gdy Globalne oświetlenie jest włączone |
| `-Drtcraft.moonShadows=0.12` | Siła cieni od księżyca (słońce = 1) |
| `-Drtcraft.handLight=true` | Pochodnia, latarnia lub inny świecący blok w dowolnej ręce oświetla otoczenie |
| `-Drtcraft.pbr=true` | Czytanie map normalnych i specular LabPBR (`_n.png`, `_s.png`) z resource packów |
| `-Drtcraft.pbrRes=128` | Największy rozmiar map PBR trzymanych na GPU (większe są zmniejszane) |
| `-Drtcraft.wetness=true` | W deszczu powierzchnie pod gołym niebem dostają błyszczącą warstwę wody |
| `-Drtcraft.debug=0` | 1 = maska cieni, 2 = kierunki powierzchni, 3 = ekspozycja na niebo, 4 = wykrywanie wody, 5 = AO, 6 = GI |

Flagi wpisuje się w launcherze: Instalacje → profil → Więcej opcji → Argumenty JVM.

### Resource packi PBR

RTCraft czyta resource packi [LabPBR](https://shaderlabs.org/wiki/LabPBR_Material_Standard): obok tekstury bloku
taki pack ma mapę normalnych (`stone_n.png`: wypukłości i szczeliny) i mapę materiału (`stone_s.png`: gładkość,
metal, świecenie). Z takim packiem kamień i cegły nabierają głębi w świetle pochodni, gładkie i metalowe bloki odbijają
niebo i mają odblaski, a świecące fragmenty świecą. Darmowe przykłady: Pretty Realistic PBR, Vanilla Mashup PBR,
Vibrant PBR (Modrinth). RTCraft nie dołącza żadnych packów. Na razie mapy działają na pełnych blokach (tych samych,
które są w geometrii RT).

### Bloki z innych modów

Niczego nie trzeba ustawiać. RTCraft czyta modele i tekstury bloków wczytane w grze, więc bloki z innych modów (i z
resource packów zmieniających modele) rzucają cienie RT w swoim prawdziwym kształcie. Lampy z modów oświetlają
otoczenie w kolorze swojej tekstury, a kolorowe szkło z modów barwi przechodzące przez nie światło słońca.

## RTCraft DLSS (osobny mod)

[dlss-mod/](dlss-mod/) to mały samodzielny mod, który dodaje do zwykłego Minecrafta 26.4 (backend Vulkan) samo
**DLSS Super Resolution**, bez ray tracingu: przycisk **DLSS** na dole Ustawień grafiki (Wył., Jakość, Zbalansowany,
Wydajność, Ultra wyd.). Używa tego samego mostka natywnego i najnowszych modeli transformer z SDK DLSS. Gdy RTCraft
jest zainstalowany, sam się wyłącza, bo RTCraft ma DLSS wbudowane. Budowanie: `gradlew -p dlss-mod build` (jar
w `dlss-mod/build/libs`); `gradlew -p dlss-mod runDlssTest` uruchamia go w świecie testowym.

## Budowanie

Wymaga JDK 25.

```sh
native\dlss\build.cmd   # opcjonalnie, Windows: buduje most DLSS do build/native (opis niżej)
./gradlew build          # plik .jar w build/libs/
./gradlew runRtTest      # gra deweloperska, która od razu wchodzi do run/saves/rt-test
./gradlew runRtCapture   # to samo, zapisuje zrzuty z RT, bez RT i diagnostyczne do run/screenshots i wychodzi
```

`runRtCapture` wczytuje też mały mod testowy z `src/testmod` (lampa, kolorowe szkło, stół i kratownica), żeby sprawdzić
bloki z innych modów; nigdy nie trafia on do wydawanego jara. Jeśli istnieje plik `run/capture-only.txt`, zapisywane są
tylko sceny, których nazwa zaczyna się od którejś z jego linii.

W logu szukaj linii `RTCraft`: wyniku testu na starcie i okresowych statystyk `RT world:` z wynikiem sondy.

### Pliki natywne w jarze

| Plik | Skąd pochodzi |
|---|---|
| `rtcraft_dlss.dll` | Własny mostek RTCraft do DLSS. Źródło: [native/dlss/rtcraft_dlss.cpp](native/dlss/rtcraft_dlss.cpp) |
| `nvngx_dlss.dll` | NVIDIA DLSS 310.9.16, bez zmian, z [NVIDIA/DLSS, tag v310.9.16](https://github.com/NVIDIA/DLSS/tree/v310.9.16/lib/Windows_x86_64/rel) |

[Workflow budujący](.github/workflows/build.yml) kompiluje mostek, sprawdza SHA-256 pliku NVIDII, buduje oba mody i
udostępnia jary razem z sumami kontrolnymi. Licencje wszystkich dołączonych części są w [NOTICE.md](NOTICE.md).

Możesz to sprawdzić samodzielnie. Jar z release to plik zbudowany ze źródeł przez GitHub Actions, bez żadnych zmian:

| RTCraft 0.2.0 | |
|---|---|
| Pobieranie | [release v0.2.0-mobs-reflections-sunlight](https://github.com/Uranium-q2/rtcraft/releases/tag/v0.2.0-mobs-reflections-sunlight) |
| Źródła | [kod z tego tagu](https://github.com/Uranium-q2/rtcraft/tree/v0.2.0-mobs-reflections-sunlight) |
| Build | [przebieg GitHub Actions](https://github.com/Uranium-q2/rtcraft/actions/runs/49597687602) |
| SHA-256 pliku `rtcraft-0.2.0.jar` | `2ff6a13c47de0da0b4218f7a8af6dd8c8f5725177b23706410d534295b8340e8` |
| SHA-256 pliku `nvngx_dlss.dll` | `d00b5b0ab29c3ca101b70c3a5ecb3a01b7ef33766a3383a28a18623083e6123e` |

Sumę kontrolną pobranego pliku pokaże w Windowsie polecenie `Get-FileHash rtcraft-0.2.0.jar` w PowerShellu.

## Shader packi

Wygląd RTCraft jest wbudowany, ale można go zmieniać **shader packami RTCraft**: zwykłymi paczkami zasobów z folderem
`assets/rtcraft/shaderpack/`, które zmieniają wartości (nasycenie, kolor cieni, kolor wody, bloom, siłę GI...)
i mogą podmienić kilka funkcji GLSL (końcową korekcję kolorów, niebo, oświetlone powierzchnie, wodę). Działają na
ray tracingu RTCraft, więc każda paczka zachowuje cienie RT, GI, odbicia i DLSS. Przykład, **Shader RTCraft: Ciepły
film**, jest na liście Paczek zasobów. Jak zrobić własną: [docs/shaderpacks.pl.md](docs/shaderpacks.pl.md).

RTCraft nie potrzebuje Iris; shader packi Iris (format OptiFine) nie działają z potokiem RTCraft. Jeśli Iris jest zainstalowany i shader pack
jest włączony, RTCraft wyłącza swoje przebiegi, żeby się nie gryzły. Shader packi nigdy nie są dołączane do moda:
ich licencje zwykle zabraniają rozpowszechniania.

## Licencja

RTCraft jest udostępniany na licencji **GNU LGPL w wersji 3 lub późniejszej** (LGPL-3.0-or-later).

W skrócie, bez mocy prawnej:

- możesz używać moda, kopiować go, zmieniać i rozpowszechniać, także w paczkach modów;
- jeśli rozpowszechniasz zmienioną wersję RTCraft, musisz udostępnić jej kod źródłowy na tej samej licencji;
- inne mody i programy mogą korzystać z RTCraft bez zmiany swojej licencji;
- mod jest dostarczany „tak jak jest”, bez żadnej gwarancji.

Dołączone pliki innych autorów mają własne licencje, opisane w [NOTICE.md](NOTICE.md); w szczególności
`nvngx_dlss.dll` firmy NVIDIA nie jest objęty LGPL.

Wiążące są wyłącznie oficjalne angielskie teksty licencji w plikach `COPYING.LESSER` (LGPL-3.0)
i `COPYING` (GPL-3.0, do którego LGPL się odwołuje). Fundacja GNU nie uznaje tłumaczeń za wiążące.
