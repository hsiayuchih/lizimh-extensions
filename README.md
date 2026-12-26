<div align="center">

<img src="assets/icon.png" width="120" alt="Lizimh 图标" />

# Lizimh Extensions

**Mihon / Komikku 系列中文漫画书源 —— 栗子漫画**

[![Latest release](https://img.shields.io/github/v/release/hsiayuchih/lizimh-extensions?style=flat-square)](https://github.com/hsiayuchih/lizimh-extensions/releases/latest)
[![License](https://img.shields.io/github/license/hsiayuchih/lizimh-extensions?style=flat-square)](LICENSE)
[![GitHub](https://img.shields.io/badge/GitHub-hsiayuchih%2Flizimh--extensions-181717?style=flat-square&logo=github)](https://github.com/hsiayuchih/lizimh-extensions)

</div>

## 简介

本仓库是面向 **Mihon / Komikku 及兼容分支** 的第三方中文漫画书源仓库，提供「栗子漫画」扩展的源码、可直接安装的 APK 和可订阅的插件商店索引。

## 安装

在 Mihon / Komikku 的插件商店中添加以下链接：

```text
https://raw.githubusercontent.com/hsiayuchih/lizimh-extensions/main/index.min.json
```

步骤（以 Mihon 中文界面为例）：

1. 打开 Mihon，进入 **更多 → 设置 → 浏览 → 插件商店**。  
   不同版本或分支可能把这一项称为「扩展仓库」「插件仓库」或「Extension repos」。
2. 点击右下角 **+ / 添加插件商店**，粘贴上面的链接并确认。
3. 返回 **浏览 → 插件**，刷新列表，找到 **Lizimh** 并安装。
4. 安装后如提示「未受信任」，点开 Lizimh 并选择 **信任**。

如应用没有安装权限，请在系统设置中允许 Mihon 安装未知应用。

## 使用

1. 打开 Mihon → **浏览 → 中文 → 栗子漫画**。
2. 可直接使用热门、最近更新、筛选、搜索、详情和章节列表。
3. 旧格式章节无需登录即可阅读。
4. 阅读新版 `$jp$` 章节前，进入 **栗子漫画 → 右上角菜单 → 设置**，填写：
   - **用户名**：栗子漫画账号
   - **密码**：栗子漫画密码
   - **官方凭证 authorization（选填）**：也可直接填写官方 App 的 `authorization` 值
5. 扩展会在需要时自动登录；阅读时长不足时自动登记官方广告奖励并重试。每日次数与冷却由服务端执行。
6. **镜像站点**位于设置页顶部，默认自动选择主站，失败自动切换备用站；也可以手动固定主站或备用站。

### 账号与隐私

- 用户名、密码与 `auth_token` 仅保存在本机 Mihon 对应图源的 `SharedPreferences` 中。
- 登录凭据只发送到栗子官方 HTTPS API 入口，不经过本仓库或第三方服务器。
- 本仓库不收集、不上传任何账号或阅读数据。

## 更新记录

详见 [CHANGELOG.md](CHANGELOG.md)。

## 免责声明

- 本项目仅供技术学习、个人使用与兼容性研究，不托管任何漫画图片或内容。
- 漫画作品、图片及相关内容的版权归原作者、出版方或平台所有。
- 使用本项目产生的任何后果由使用者自行承担；请遵守所在地法律法规及目标服务的使用条款。
- 本项目可能因目标站点接口、域名、签名或权限策略变化而失效，维护者不对持续可用性作保证。

## 许可证

本项目基于 [MIT License](LICENSE) 开源。

## 致谢

- [keiyoushi/extensions-source](https://github.com/keiyoushi/extensions-source) — 扩展构建规范与 KeiSource API
- [Mihon](https://github.com/mihonapp/mihon) — Android 漫画阅读器
- 所有为中文漫画阅读生态作出贡献的开源项目与维护者
