# 第三方组件与模型说明

ColorTrace 自有代码以 Apache-2.0 发布。随包组件和模型保留各自许可；代码许可不改变模型权重及训练数据的用途限制。

| 组件或资产 | 来源与许可 | 在本项目中的用途 |
|---|---|---|
| NP3 编解码、二进制模板及测试样本 | [ssssota/nikon-flexible-color-picture-control](https://github.com/ssssota/nikon-flexible-color-picture-control)，MIT；Copyright (c) 2025 TOMIKAWA Sotaro | TypeScript 格式布局与读写逻辑的 Kotlin 移植；13 个上游样本及解析期望值用于回归 |
| Nikon PTP/IP 服务发现参考 | [Klinola/nivue](https://github.com/Klinola/nivue)，Apache-2.0 | Z30 手机热点 mDNS / DNS-SD 服务发现参考；详见 [联机指南](docs/z30-phone-hotspot.md) |
| selfie_multiclass ONNX | [senty-au/selfie_multiclass_256x256-ONNX](https://huggingface.co/senty-au/selfie_multiclass_256x256-ONNX)，Apache-2.0 | 本地语义分割 |
| YuNet ONNX | [OpenCV Zoo](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet)，MIT（许可随包附 `assets/third_party/YuNet-MIT.txt`） | 人脸定位 |
| MediaPipe Face Mesh | [Google 预训练权重](https://storage.googleapis.com/mediapipe-assets/face_landmark.tflite)、[关键点索引](https://github.com/google-ai-edge/mediapipe/blob/master/mediapipe/python/solutions/face_mesh_connections.py)，Copyright 2021 The MediaPipe Authors，索引按 Apache-2.0 使用 | 468 点轮廓及五官保护；权重随源码和 APK 分发 |
| OpenCV Android | [OpenCV](https://opencv.org/)，Apache-2.0 | 图像处理与 DNN 推理 |
| Kotlin、AndroidX、Compose | 对应项目的 Apache-2.0 许可 | Android 应用与界面 |
| 自训 encoder_cnn128.onnx | 本项目训练；训练数据包含 DIV2K，限非商用研究 | 本地追色编码器；按非商用研究/自用定位分发 |

NP3 移植涉及的源码包括 `app/src/main/java/com/colortrace/engine/np3/` 中的配方结构、编解码和基础二进制模板。上游完整 MIT 许可位于 `app/src/main/assets/third_party/NP3-MIT.txt`，同时打包到 APK 的 `assets/third_party/NP3-MIT.txt`。

Face Mesh 使用 [MediaPipe 无注意力模型](https://github.com/google-ai-edge/mediapipe/blob/master/mediapipe/modules/face_landmark/face_landmark_cpu.pbtxt)，预期权重 SHA-256 为 `1055cb9d4a9ca8b8c688902a3a5194311138ba256bcc94e336d8373a5f30c814`。随附的原始权重采用 Apache-2.0，见 [MediaPipe 维护者对源码与模型许可的说明](https://github.com/google-ai-edge/mediapipe/issues/6355)。

Apache-2.0 许可全文见仓库根 `LICENSE`，APK 中亦附带 `assets/third_party/Apache-2.0.txt`。本项目与尼康无隶属关系；相机品牌及型号名称用于说明文件格式和兼容性。
