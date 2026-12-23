# 更新日志

格式参照 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.0.0/)，版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

本仓从 1.1.9.2 起记录。1.1.9.1 及更早版本的更新日志与安装包见归档仓 [Lin-Shizuku](https://github.com/Linwan-yn/Lin-Shizuku)。

每条的写法：一件事一条，先说结果，再说机制；超长内容拆行不堆在一句里。

## [1.1.9.2] - 2026-12-23

### 新增

- 更新包下载改由前台服务 `UpdateDownloadService` 承载
  - 常驻进度通知：`19% · 12.4 MB / 64.5 MB`
  - 切后台、退出设置页都不再中断
  - 完成与失败在同一通知位改写文案，点击直达「软件更新」页
- 模块卡片支持 `module.prop` 的 `banner=` 封面
  - 卡片顶部 104dp 圆角横幅 + 下沿渐变遮罩
  - 三级回退读取（缓存 → 直读 → shell 取回），并落盘缓存
- WebUI 改用 `https://lin.webui/` 虚拟域
  - 由 `WebViewAssetLoader` 按请求流式读取 `webroot`，零复制零落地
  - 内容指纹未变时跳过重复复制

### 变更

- 模块 description 不再截断为 3 行，改为 13sp / 行高 19sp 自然换行

### 修复

- UserService：`createPackageContextAsUser` 之前先回填 `mBoundApplication.appInfo`
  - 此前该字段为 null，平台 Context 构造必然 NPE，只能退到手动构造
- UserService：`Application.attach` 后补 `LoadedApk.mApplication`
  - 修复 `Application.onCreate` 每轮抛 `getApplicationContext(...) must not be null`
  - AutoJS 等应用因此不再每 30 秒重建一次用户服务
- `Application.onCreate` 失败日志改打完整 cause 链与现场探针，不再只有 message 为 null 的外层异常
