<div align="center">

# colortrace-android · 追色引擎

**把一张参考图的色调、影调，追到你的照片上。**

[![License](https://img.shields.io/badge/License-Apache--2.0-blue)](LICENSE)
[![Version](https://img.shields.io/badge/version-1.1-blue)](https://github.com/yanghonghui312/colortrace-android/releases/tag/v1.1)
![Platform](https://img.shields.io/badge/platform-Android-3DDC84?logo=android&logoColor=white)
![minSdk](https://img.shields.io/badge/minSdk-26-8BC34A)
![Kotlin](https://img.shields.io/badge/Kotlin-2.0-7F52FF?logo=kotlin&logoColor=white)
![OpenCV](https://img.shields.io/badge/OpenCV-5.0.0-5C3EE8?logo=opencv&logoColor=white)

</div>

Kotlin / C++ 实现，全部追色与图像推理在手机本机完成，**离线可用**；
追色预设可导出 / 导入（自包含 JSON），一次拟合处处复用。

<p align="center">
  <img src="screenshots/demo.gif" width="640" alt="对比画布：原图（左）→ 追色后（右），右上角为参考图">
</p>

## main 分支（v1.2 源码，APK 待发布）

- **NP3 色彩引擎**：改进颜色分级标定、迁移和分块导出；完善输入校验，云创与普通精修共用混色/分级。
- **胶片颗粒 V2**：经典兼容路径及四种新风格（彩负、人像、黑白、高感），每种六档，支持微调、按成片尺寸预览和 100% 局部查看；旧配方保留原参数。
- **人像精修**：YuNet 人脸框与五点、Face Mesh 468 点轮廓及五官保护、分离面部与身体皮肤；纹理保留磨皮默认关闭，支持单张与批量导出，面部缺网格时有保守回退。
- **性能**：并行/分条处理 NP3、分区追色与精修，局部磨皮复用工作线程，并行重建人像蒙版，减少全尺寸导出峰值内存。

以上为开发阶段已同步的源码，`main` 版本号 1.2（5）；已发布下载仍为 v1.1。开发记录包含针对指定手机、样图、模拟器的阶段性回归，尚未在此独立发布快照运行整套回归；低内存设备、长期原尺寸批处理及极端人像姿态仍待验证。联机自动套预设并后台保存成片为后续开发内容，未在本次更新加入。

## v1.1

尼康 Z30 使用原厂固件即可加入手机热点。完成首次配对后，打开机身「自动发送」，拍摄的 JPEG 会自动进入调色页。切到其他应用后可继续收图。请参阅 [配对与后台设置](docs/z30-phone-hotspot.md)。

**下载**：[v1.1 Release](https://github.com/yanghonghui312/colortrace-android/releases/tag/v1.1)。分发 APK 面向 **64 位 ARM 手机（arm64-v8a），Android 8.0+**。源码也可构建 x86_64 模拟器版本。

由同签名的旧版本升级时直接覆盖安装，保留应用数据和预设库；先备份重要预设，安装失败时保留原应用。分发包沿用此前的 debug 签名，自行编译产生的 debug 签名通常不同。

## 功能

- **三种追色方法**：AI 追色（CNN 编码器）/ 经典统计（LAB Reinhard）/ 影调保真（最优传输）
- **云创预设**：导入尼康柔性优化校准（.np3，云创/相机/NX Studio 导出），
  机内同源渲染——色调曲线（含压暗增饱和副作用）+ 影调 + 清晰度/锐化 +
  色彩混合器 + 色彩分级；与追色预设同库分类存放、互斥直套，强度滑杆/
  精修/胶片全部可用
- **联机拍摄**：USB OTG（PTP）或 Wi-Fi（PTP/IP；含 Z30 手机热点模式），照片自动传入编辑会话，
  按当前预设/精修/胶片出图；JPEG 原图另存相册，失败提示并保留私有原图
- **分区保护**：selfie_multiclass 语义分割（皮肤/头发/衣物/背景）+ YuNet 人脸定位，
  人像追色不误伤肤色；任一路径失效自动回退点态色彩域锁定
- **精修与曲线**：曝光、对比、白平衡、色相等基础调整，以及锐化、清晰度、混色器、
  色彩分级与可编辑曲线；云创和追色会话共用编辑面板
- **胶片质感**：柔光 / 光晕 / 颗粒三件套，各带独立开关；main 新增多风格六档颗粒及输出尺寸预览
- **人像精修（main）**：定位框、分色蒙版、五官保护以及多尺度纹理保留磨皮
- **对比画布**：前后分割对比（拖线 1:1 跟手）+ 画布直方图
- **预设库**：设备端 fit 存档 / 云创预设 / 导入导出 `.colortrace.json`
  （自包含 JSON，方便备份与分享）；全部 / 追色 / 云创 三分类页签
- **批量导出**：前台服务 + 通知栏进度 + 断点续传（强杀后接着导）
- **全分辨率导出**：分块管线，60MP 直出；JPEG 4:4:4 流式编码
- **会话恢复**：覆盖安装/进程被杀后从「继续上次编辑」一键重建
- **编辑历史**：撤销/重做、历史跳转及跨预设来源恢复；移除云创风格后仍可精修和导出

**v1.0 发布包**的实际验证机身为尼康 Z30（USB / 相机热点）；反向联机不在该发布包的已验证范围。其他机型仍需分别验证。

**v1.1 更新**：修复帮助页闪退；完善 USB 设备识别、连接生命周期及照片保存；增加 Z30 原厂固件连接手机热点的联机收图入口、配对、发现、有限断线恢复及 JPEG 校验和回执。开发阶段在 Z30 与 vivo 测试机上验证了停留桌面时连续收图；长时间锁屏、跨网段自动恢复、其他机型仍未验收。详见 [Z30 手机热点联机指南](docs/z30-phone-hotspot.md)。

## 使用

1. **选参考图**：欢迎屏从相册选一张风格参考图（或打开预设库载入历史预设；
   也可导入 .np3 云创预设或连接相机联机拍摄）
2. **选照片 → 追色**：支持多选，设备端现场拟合（云创预设跳过追色直接套用）
3. **编辑页调整**：强度滑杆、保护模式（关闭 / 肤色锁定 / 分区保护）、正中可换方法、
   精修面板与胶片感页签实时出图
4. **保存** ▾：单张 / 批量 × 原始尺寸 / 预压缩（短边 1920），批量切后台照常跑
5. 左上角 **ⓘ**：使用帮助、关于与诊断、运行日志查看/复制

## 快速开始

### 环境要求

| 组件 | 版本 |
|---|---|
| JDK | 17 |
| Android SDK | compileSdk 34 / minSdk 26 / targetSdk 34 |
| NDK | **27.3.13750724**（写死在 `app/build.gradle.kts`，避免各机器漂移） |
| CMake | 3.22.1（SDK 自带） |
| Gradle | 8.7（随仓附 wrapper，首次使用会下载 Gradle） |
| OpenCV | `org.opencv:opencv:5.0.0`（MavenCentral，自动拉取） |

### 构建

三个 ONNX 模型（约 23MB）随仓库分发在 `.models/`。对于 main 分支，要获得完整五官保护，请另外从 [MediaPipe 官方权重地址](https://storage.googleapis.com/mediapipe-assets/face_landmark.tflite) 准备 `face_landmark.tflite` 至 `.models/`，并核对 SHA-256：

`1055cb9d4a9ca8b8c688902a3a5194311138ba256bcc94e336d8373a5f30c814`

该模型权重目前未随仓库分发。缺失时人像模块使用保守回退，完整 Face Mesh 回归需先补齐模型。

```bash
git clone https://github.com/yanghonghui312/colortrace-android.git
cd colortrace-android
./gradlew assembleDebug          # Debug APK
./gradlew installDebug           # 装到已连接设备
```

- 推荐 Android Studio 直接打开仓库根目录；命令行构建需先配置
  `ANDROID_SDK_ROOT` 或 `local.properties` 的 `sdk.dir`（后者不入库）。
- 国内网络首次构建慢，可把 `gradle/wrapper/gradle-wrapper.properties` 的
  `distributionUrl` 临时换成镜像源（如腾讯云）。
- native 部分（`app/src/main/cpp/`）为 NEON 优化的 C++ 内核：LAB 色彩转换、
  四区融合、LUT 查表、统计归约——与 Kotlin 实现逐位等价（金标测试保证）。
  ABI 只编 `arm64-v8a`（真机）与 `x86_64`（模拟器）。

### 测试

插桩测试（androidTest）带**金标对拍**：预先生成的参考输出
（`app/src/androidTest/assets/goldens/`）逐位/带容差比对，覆盖引擎全部模块
（LAB、编码器、统计、分区、胶片、NP3、批量、续传、会话与 UI 状态）。v1.0 对应源码已在 API 34 / x86_64 模拟器通过 **221/221** 项回归。

测试仅在专用模拟器运行，避免测试流程影响日常使用的数据。先构建测试包，再明确指定模拟器：

```bash
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5554 install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5554 shell am instrument -w com.colortrace.poc.test/androidx.test.runner.AndroidJUnitRunner
```

`emulator-5554` 应替换为 `adb devices` 中实际的模拟器编号。测试会创建并清理测试数据，不能在用户日常使用的手机上执行。

## 模型

| 模型 | 大小 | 来源 | 许可 |
|---|---|---|---|
| `encoder_cnn128.onnx` | 6.8MB | 本项目自训（1.71M 参数；训练数据含 DIV2K） | 非商用研究/自用定位，见下方说明 |
| `selfie_multiclass.onnx` | 16.5MB | [MediaPipe selfie_multiclass 的 ONNX 转换](https://huggingface.co/senty-au/selfie_multiclass_256x256-ONNX) | Apache-2.0 |
| `yunet.onnx` | 230KB | [OpenCV Zoo](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet) | MIT |
| `face_landmark.tflite` | 1.24MB | [MediaPipe Face Mesh](https://storage.googleapis.com/mediapipe-assets/face_landmark.tflite) | 独立准备；见第三方说明 |

## 目录结构

```
├── app/src/main/
│   ├── cpp/                    # NDK 内核（C++/NEON，逐位等价 Kotlin 版）
│   ├── java/com/colortrace/
│   │   ├── engine/             # 追色引擎：LAB/编码器/统计/分区/胶片/LUT
│   │   ├── engine/np3/         # NP3 编解码、曲线和渲染
│   │   ├── tether/             # USB / PTP-IP 联机、相册与缓存
│   │   ├── poc/                # 应用层：仓库、批量、预设、快照、分块管线
│   │   └── poc/ui/             # Compose UI（M3 令牌化主题）
│   └── res/
├── app/src/androidTest/        # 插桩测试 + 金标资产（goldens/）
├── .models/                    # 三个 ONNX 模型（随仓库分发，≈23MB）
└── icon/                       # 纯矢量自适应图标（SVG 设计源 + VectorDrawable）
```

## 许可

本项目自有代码以 **Apache-2.0** 发布（见 [LICENSE](LICENSE)）。NP3 编解码移植、二进制模板和上游测试样本保留 **MIT** 许可；完整文本随源码和 APK 分发，见 [第三方说明](THIRD_PARTY_NOTICES.md)。随包分发的第三方模型与依赖：
selfie_multiclass（Apache-2.0）· YuNet（MIT）· OpenCV（Apache-2.0）·
Kotlin/Compose（Apache-2.0）。

自训编码器训练数据含 DIV2K，模型权重按非商用研究/自用定位分发；代码的 Apache-2.0 许可不代表模型用途限制被取消。

## 致谢

- [ColorFM](https://github.com/cszn/ColorFM)（Apache-2.0）—— 自训编码器的架构蓝本
- [MediaPipe selfie_multiclass](https://huggingface.co/senty-au/selfie_multiclass_256x256-ONNX)（Apache-2.0）—— 语义分区随包模型
- [OpenCV Zoo · YuNet](https://github.com/opencv/opencv_zoo)（Apache-2.0）—— 人脸检测权重
- [nikon-flexible-color-picture-control](https://github.com/ssssota/nikon-flexible-color-picture-control)（MIT，Copyright (c) 2025 TOMIKAWA Sotaro）—— NP3 编解码、基础模板及测试样本的来源
