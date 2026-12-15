# Third-party components

RTCraft and RTCraft DLSS are licensed under LGPL-3.0-or-later (`COPYING.LESSER`, `COPYING`). That licence does **not**
cover the components below, which keep their own.

| File | Origin | Licence |
|---|---|---|
| `natives/windows-x64/nvngx_dlss.dll` | NVIDIA DLSS SDK 310.9.16, unmodified, from [NVIDIA/DLSS at tag v310.9.16](https://github.com/NVIDIA/DLSS/tree/v310.9.16/lib/Windows_x86_64/rel). SHA-256 `d00b5b0ab29c3ca101b70c3a5ecb3a01b7ef33766a3383a28a18623083e6123e` | [NVIDIA RTX SDKs License](https://github.com/NVIDIA/DLSS/blob/v310.9.16/LICENSE.txt) |
| `natives/windows-x64/rtcraft_dlss.dll` | RTCraft's own bridge, built from [native/dlss/rtcraft_dlss.cpp](native/dlss/rtcraft_dlss.cpp) by [the build workflow](.github/workflows/build.yml); links NVIDIA's `nvsdk_ngx_s.lib` from the same SDK | LGPL-3.0-or-later; the linked NVIDIA library: NVIDIA RTX SDKs License |
| `META-INF/jars/fabric-api-*.jar` (RTCraft only) | [Fabric API](https://github.com/FabricMC/fabric) | Apache-2.0 |
| Fonts in `resourcepacks/smooth_font*` (RTCraft only) | Fira Sans, Varela Round, Lato | SIL Open Font License 1.1 (text next to each font pack) |

This software contains source code provided by NVIDIA Corporation. NVIDIA, NVIDIA RTX and DLSS are trademarks of NVIDIA
Corporation. RTCraft is not made or endorsed by NVIDIA, Mojang or Microsoft.
