# Third-party notices / 第三方声明

本项目基于以下开源项目或二进制依赖构建，版权归各自作者所有，使用与再分发须遵守其许可：

| 组件 | 位置 | 许可 | 说明 |
| --- | --- | --- | --- |
| LSPosed / Xposed API | `.libs/api-82.jar` | Apache-2.0 | 仅供编译期使用，运行时由 LSPosed 框架提供 |
| Mozilla Rhino | `.libs/rhino.jar` | MPL-2.0（部分工具另有许可） | JavaScript 脚本引擎；完整许可文本见 `docs/third_party/rhino-*.txt` |
| SILK SDK（Skype Limited） | `app/src/main/cpp/silk/`，产物 `app/src/main/jniLibs/*/libsilk_codec.so` | BSD 风格许可（见各源码文件头） | SILK 编解码实现，源自 kn007/silk-v3-decoder 收录的 SDK |
| LSPosed | 运行时依赖 | GPL-3.0 | 模块宿主框架，需用户自行安装 |
| WAuxiliary | 设计参考 | 见其仓库 | 脚本系统思路参考 |
| kn007/silk-v3-decoder | 代码来源 | 见其仓库 | SILK 源码参考 |

仓库内 `samples/` 的模板脚本只使用公开、无需密钥的占位图源（如 picsum.photos）演示结构；
用户自行接入的音乐 / 图片 API 均为外部服务，与本项目无隶属关系，其可用性与使用条款由各服务方决定。

如发现遗漏或许可冲突，请邮件联系 kuxia9007@gmail.com，我会尽快处理。
