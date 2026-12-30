# Galaxy Buds SSC for HyperOS

让小米手机通过 Samsung Seamless Codec（SSC / SSC UHQ）连接 Galaxy Buds，并开启系统空间音频 + 耳机头部追踪的 LSPosed / Zygisk Next 模块。

<img src="1.jpg" width="360" alt="实机预览">

> [!WARNING]
> **不负责适配。** 目前只在 **小米 17 Ultra + 澎湃 OS 4（HyperOS 4 / Android 17）** 上实测过。
> 其他机型或系统用不了，请自行根据源码适配，不接受适配需求。

## 功能

- **SSC 编码**：SSC 标准 48kHz / 24bit，SSC UHQ 96kHz / 24bit，走 CPU 软编码
- **码率档位**：自适应 / 高音质 / 均衡 / 连接优先（UHQ 584/291/152 kbps，标准 192/128/88 kbps）
- **360 空间音频**：注入音频 HAL，用系统自带的 Spatializer 渲染，Galaxy Buds 提供头部追踪
- **Galaxy Buds 管理器联动**：360 音频、头部追踪、UHQ 开关都能直接用
- **一键强制切换 LC3 / SSC**：内置双模 CSIP 耳机策略切换工具，一键强制切到 LE Audio（LC3）或切回经典 A2DP（SSC），免去反复开关重连
- **WebUI 控制台**（SukiSU Ultra）：实时查看 SSC / LC3 编码与码率、空间音频与头追状态，一键切换编码器（SSC / LC3 / AAC / SBC）、采样率、码率，重启蓝牙/音频 HAL，查看实时日志

## 文件说明

从 [Releases](../../releases) 下载：

| 文件 | 说明 |
|---|---|
| `GalaxyBuds-SSC-HyperOS-1.0.1.apk` | LSPosed 模块，负责 SSC 编码注入和 Buds 管理器联动 |
| `GalaxyBuds-SSC-HyperOS-spatializer-1.0.1.zip` | KernelSU 模块（需要 Zygisk Next），负责注入音频 HAL 打开空间音频，内置 WebUI 控制台与一键 LC3/SSC 切换 |

## 环境要求

- 小米 17 Ultra，澎湃 OS 4（Android 17，arm64）
- Root：SukiSU Ultra（WebUI 需要它）
- LSPosed（libxposed API 102）
- Zygisk Next
- Galaxy Buds 管理器（实测耳机：Galaxy Buds4 Pro）

## 安装

1. 安装 `GalaxyBuds-SSC-HyperOS-1.0.1.apk`，在 LSPosed 里启用，作用域勾选：
   - 系统框架（system）
   - 蓝牙（`com.android.bluetooth`）
   - 设置（`com.android.settings`）
   - 手机管家（`com.miui.securitycenter`）
   - Galaxy Buds 管理器（`com.samsung.accessory.budsunitemgr`、`com.samsung.accessory.paranmgr`）
2. 在 SukiSU Ultra 里刷入 `GalaxyBuds-SSC-HyperOS-spatializer-1.0.1.zip`（需要先装好 Zygisk Next）。
3. 重启手机。
4. 连接 Galaxy Buds，在 SukiSU Ultra 模块页点「打开」进入控制台查看状态。

> 更新后如果新增了作用域，LSPosed 不会自动勾上，需要手动检查一遍。

## 从源码构建

- LSPosed 模块：`./gradlew :app:assembleRelease`（NDK 30.0.16138531）
- 空间音频模块：`spatializer-zn/build.ps1`（Windows）或 `spatializer-zn/build.sh`

## 许可

见 [LICENSE](LICENSE) 和 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
