# RTCraft

[English](README.md) · **Polski** · [Architektura](docs/architecture.pl.md)

Eksperymentalny **sprzętowy ray tracing** dla Minecraft: Java Edition 26.4 (Fabric).

Minecraft 26.4 ma nowy backend graficzny Vulkan (`com.mojang.renderpearl`). RTCraft podpina się pod
niego, włącza rozszerzenia Vulkan do ray tracingu na urządzeniu, które tworzy sama gra, i używa rdzeni
RT karty graficznej (`VK_KHR_acceleration_structure` + `VK_KHR_ray_query`) wewnątrz gry.

Działa tylko po stronie klienta. Na serwerach działa jak każdy inny mod graficzny.

> **Stan:** wczesna faza. Cienie od słońca i księżyca liczone ray tracingiem są już widoczne w grze
> (sprawdzone na RTX 5070). Plan prac jest niżej.

## Jak to działa

1. **Włączenie RT w karcie.** Minecraft ma listę opcjonalnych zestawów rozszerzeń Vulkan, które
   włącza, jeśli karta je obsługuje. Mixin dopisuje do niej zestaw do ray tracingu
   (`VK_KHR_acceleration_structure`, `VK_KHR_ray_query`, `VK_KHR_deferred_host_operations`,
   `bufferDeviceAddress`). Na kartach bez RT gra po prostu go pomija i działa bez zmian.
2. **Test na starcie.** Zaraz po uruchomieniu karty mod buduje strukturę z jednym trójkątem, a shader
   wypuszcza w nią dwa promienie. Jeśli oba wyniki nie zgadzają się z oczekiwanymi, RT zostaje wyłączony.
3. **Struktura świata.** Każda sekcja 16×16×16 bloków wokół gracza jest zamieniana na trójkąty
   (tylko widoczne ściany, także na styku z sąsiednimi sekcjami) i dostaje własny BLAS. TLAS jest
   przebudowywany co tick, względem sekcji gracza, więc zachowuje pełną precyzję także daleko od środka
   świata. Zmiana bloku przebudowuje tylko jego sekcję. Geometria pochodzi z samego świata, a nie
   z renderera, więc działa tak samo z grafiką vanilla i z Sodium.
4. **Cienie.** Zaraz po narysowaniu świata shader obliczeniowy odtwarza z bufora głębi pozycję każdego
   piksela w świecie, wylicza kierunek jego powierzchni i wypuszcza kilka promieni w obrębie tarczy słońca.
   Powierzchnie w cieniu stają się ciemniejsze i chłodniejsze, oświetlone lekko cieplejsze. Piksele pod
   dachem (jaskinie, domy) zostają z oświetleniem vanilla, więc słońce nigdy nie przyciemnia miejsc
   oświetlonych pochodniami. W nocy księżyc rzuca słabe cienie. Przy włączonym shader packu Iris przebieg
   jest pomijany.
5. **Sonda.** Co 5 sekund shader testowy wypuszcza promień z oczu gracza prosto w dół i porównuje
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
| 4 | Woda z RT (fale, odbicia, Fresnel, odblask słońca) + ambient occlusion z RT | woda zrobiona, AO w planach |
| 5 | Globalne oświetlenie (jedno odbicie), akumulacja w czasie + odszumianie, liczenie w obniżonej rozdzielczości | w planach |
| 6 | Integracja z Iris: udostępnienie TLAS i wyników RT shader packom (rozszerzenie Iris albo fork na LGPL) | w planach |

Obecne ograniczenia geometrii:

- Uwzględniane są pełne nieprzezroczyste bloki i liście. Płoty, półbloki, schody, szkło i inne niepełne
  bloki jeszcze nie rzucają cieni RT; moby dostają cień, ale same go nie rzucają.
- Zamiana sekcji na trójkąty działa na wątku klienta z limitem 3 ms na tick. Powinna trafić do osobnego wątku.
- Zasięg RT to 8 chunków (`-Drtcraft.radius=<chunki>`).

## Wymagania

- Minecraft: Java Edition **26.4** z backendem Vulkan
- Fabric Loader ≥ 0.20.1, Fabric API
- Karta i sterownik z obsługą ray query w Vulkanie (NVIDIA RTX 20 lub nowsze, AMD RX 6000 lub nowsze,
  Intel Arc)

## Opcje

W grze: **Opcje → Ustawienia grafiki → RTCraft (ray tracing)** ma cztery przełączniki: **Grafika RT** (wszystko,
co rysuje RTCraft), **Woda RT**, **Filmowy wygląd** (bloom, żywsze kolory, ciepła łuna wokół słońca) i
**Własne niebo** (kolorowe niebo, okrągłe słońce i księżyc, gwiazdy, miękkie chmury zamiast kanciastych), oraz
suwak **Skala renderowania**: świat rysuje się w niższej rozdzielczości i jest wyostrzany do rozmiaru okna,
interfejs zostaje ostry. Na RTX 5070 w 1920x1080 ze wszystkimi efektami RT: 585 FPS przy 100%, 944 FPS przy 67%,
1262 FPS przy 50%. Na kartach NVIDIA RTX jest też przycisk **DLSS** (Wył., Jakość, Zbalansowany, Wydajność,
Ultra wyd.): DLSS Super Resolution rysuje świat w niższej rozdzielczości i odtwarza ostry, wygładzony obraz w pełnej
rozdzielczości, który wygląda dużo lepiej niż sama Skala renderowania przy podobnej prędkości. Gdy DLSS jest
włączone, rozmiar renderowania wynika z jego trybu, a suwak jest pomijany. **Czcionka** zamienia kwadratową
pikselową czcionkę na gładką, wygładzaną: Fira Sans, Varela Round albo Lato (wszystkie na licencji SIL Open Font
License 1.1), albo Wył. dla klasycznej. Z Wodą RT woda ma głębię (w kilka bloków przechodzi w zielony turkus),
lustrzane odbicia liczone promieniami i jasny odblask słońca; pod wodą obraz ciemnieje z głębokością, a słońce
świeci przez fale smugami światła liczonymi ray tracingiem (noktowizja i moc przewodnika nadal rozjaśniają jak w
wanilii). Wszystko zapisuje się w
`config/rtcraft.properties`; Gładki tekst i czysta tekstura wody używana przez Wodę RT to wbudowane paczki zasobów,
więc widać je też (i można przełączać) w ekranie Paczek zasobów.

Zaawansowane ustawienia to flagi JVM:

| Flaga JVM | Działanie |
|---|---|
| `-Drtcraft.disable=true` | Nigdy nie włączaj ray tracingu |
| `-Drtcraft.radius=8` | Zasięg RT wokół gracza, w chunkach |
| `-Drtcraft.noShadows=true` | Wyłącza cienie |
| `-Drtcraft.shadowRays=4` | Liczba promieni cienia na piksel (więcej = gładszy półcień) |
| `-Drtcraft.shadowStrength=1.0` | Jak ciemne są cienie (0 = brak) |
| `-Drtcraft.shadowSoftness=0.035` | Wielkość źródła światła (szerokość półcienia) |
| `-Drtcraft.tint=1.0` | Ciepło-zimna korekta kolorów w świetle i w cieniu (0 = brak) |
| `-Drtcraft.aoStrength=0.7` | Siła cieniowania kątów (AO) z RT (0 = wyłączone) |
| `-Drtcraft.aoRays=3` | Liczba promieni AO na piksel |
| `-Drtcraft.bloom=0.45` | Siła poświaty (bloom) |
| `-Drtcraft.lightShadows=1.0` | Siła cieni od pochodni i innych świecących bloków (0 = brak) |
| `-Drtcraft.debug=0` | 1 = maska cieni, 2 = kierunki powierzchni, 3 = ekspozycja na niebo, 4 = wykrywanie wody, 5 = AO |

Flagi wpisuje się w launcherze: Instalacje → profil → Więcej opcji → Argumenty JVM.

## Budowanie

Wymaga JDK 25.

```sh
native\dlss\build.cmd   # opcjonalnie, Windows: buduje most DLSS do build/native (opis niżej)
./gradlew build          # plik .jar w build/libs/
./gradlew runRtTest      # gra deweloperska, która od razu wchodzi do run/saves/rt-test
./gradlew runRtCapture   # to samo, zapisuje zrzuty z RT, bez RT i diagnostyczne do run/screenshots i wychodzi
```

W logu szukaj linii `RTCraft`: wyniku testu na starcie i okresowych statystyk `RT world:` z wynikiem sondy.

## Shader packi i Iris

Iris ma licencję LGPL-3.0, więc RTCraft może go rozszerzyć albo dołączyć własny fork razem z kodem
źródłowym. Shader packi nie są dołączane do moda: ich licencje zwykle zabraniają rozpowszechniania
(na przykład SEUS), więc zostają w folderze `shaderpacks/` gracza.

## Licencja

RTCraft jest udostępniany na licencji **GNU LGPL w wersji 3 lub późniejszej** (LGPL-3.0-or-later).

W skrócie, bez mocy prawnej:

- możesz używać moda, kopiować go, zmieniać i rozpowszechniać, także w paczkach modów;
- jeśli rozpowszechniasz zmienioną wersję RTCraft, musisz udostępnić jej kod źródłowy na tej samej licencji;
- inne mody i programy mogą korzystać z RTCraft bez zmiany swojej licencji;
- mod jest dostarczany „tak jak jest”, bez żadnej gwarancji.

Wiążące są wyłącznie oficjalne angielskie teksty licencji w plikach `COPYING.LESSER` (LGPL-3.0)
i `COPYING` (GPL-3.0, do którego LGPL się odwołuje). Fundacja GNU nie uznaje tłumaczeń za wiążące.
