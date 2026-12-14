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
| `rt/SectionMesher.java` | Siatka zajętości 18³ z obramowaniem → widoczne ściany bloków (we współrzędnych sekcji). |
| `rt/RtProbe.java` | Testowy shader, który wypuszcza jeden promień i odczytuje odległość trafienia. |
| `rt/GpuAlloc.java` | Alokator VMA z adresami buforów w pamięci GPU; bufory `DEVICE` / `UPLOAD` / `READBACK`. |
| `rt/VkMem.java` | Prosty pomocnik do buforów Vulkan (używany przez test na starcie) i `check()` dla `VkResult`. |
| `rt/ShaderCompiler.java` | GLSL → SPIR-V 1.4 przez bibliotekę shaderc dołączoną do Minecrafta. |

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
2. **Zrzut danych.** Dla sekcji w zasięgu RT zajętość bloków (`!isAir && canOcclude`) jest kopiowana
   do siatki 18³: sekcja plus jedna warstwa bloków od 6 sąsiadów. Niezaładowani sąsiedzi liczą się
   jako pełni (bez ścian), przestrzeń nad światem jako powietrze.
3. **Trójkąty.** Każdy pełny blok dodaje ścianę z każdej strony, po której sąsiad jest pusty. Sekcje
   całkiem zakopane nie mają trójkątów i nie dostają BLAS-a.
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

## Dalej: cienie z ray tracingu (etap 3)

Plan pierwszego widocznego efektu:

1. Znaleźć miejsce w klatce renderpearl, w którym kończy się rysowanie świata (główny obraz i bufor
   głębi jako `VulkanGpuTexture`), i dostać ich uchwyty `VkImage` / `VkImageView`.
2. Po nieprzezroczystej geometrii świata uruchomić shader obliczeniowy: odtworzyć pozycję każdego
   piksela w świecie z głębi i odwrotnej macierzy widoku i projekcji, wypuścić jeden promień w stronę
   słońca i przyciemnić piksel, jeśli promień w coś trafi.
3. Utrzymać TLAS przez całą klatkę (dwa bufory na zmianę, bo przebudowa co tick i rysowanie klatek
   działają z różną częstotliwością).
4. Dodać opcję wyłączenia efektu i liczenia w połowie rozdzielczości.
