# RTCraft

Eksperymentalny mod Fabric dla Minecraft Java 26.4, który ma używać **sprzętowego ray tracingu**
(rdzeni RT, Vulkan `VK_KHR_ray_query`) w nowym backendzie Vulkan gry (`com.mojang.renderpearl`).

Tylko po stronie klienta. Działa na serwerach jak każdy mod graficzny.

## Plan

| Etap | Cel | Status |
|---|---|---|
| 0 | Rozpoznanie backendu `renderpearl` (tworzenie `VkDevice`, kolejki, bufory, przebiegi renderowania) | zrobione |
| 1 | Włączenie rozszerzeń `VK_KHR_acceleration_structure`, `VK_KHR_ray_query`, `VK_KHR_buffer_device_address`, `VK_KHR_deferred_host_operations` przy tworzeniu urządzenia + test promieni na RTX 5070 | zrobione (test OK, 154 ms) |
| 2 | BLAS na sekcję 16³ (własny mesher z bloków świata, działa z Sodium i bez) + TLAS co tick | zrobione (2028 sekcji, 1,6 mln trójkątów, 102 MB; sonda zgodna 4/4) |
| 3 | Cienie od słońca liczone `rayQueryEXT` w pełnoekranowym przebiegu, nakładane na obraz | – |
| 4 | RT ambient occlusion + odbicia na wodzie | – |
| 5 | GI (1 odbicie), akumulacja czasowa + odszumianie, liczenie w obniżonej rozdzielczości | – |
| 6 | Integracja z Iris: udostępnienie TLAS / wyników RT shader packom (fork Iris na LGPL albo API) | – |

## Iris

Iris jest na licencji LGPL-3.0, więc da się go rozszerzyć albo zrobić fork, jeśli udostępni się źródła zmian.
SEUS **nie może** być dołączony do moda (licencja autora). Shader packi zostają osobno w `shaderpacks/`.

## Budowanie

Wymaga JDK 25.

```powershell
$env:JAVA_HOME = "C:\Program Files\JetBrains\IntelliJ IDEA 2026.2.3\jbr"
.\gradlew.bat build
```

Gotowy plik: `build/libs/rtcraft-<wersja>.jar`.
