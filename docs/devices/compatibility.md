# 机型兼容表

> 状态说明：✅ 已实机验证可用　⚠️ 可用但有限制　❓ 已做代码适配或理论兼容，待更多实机反馈　❌ 无法接管。  
> 选包、U 盘 / ADB 安装、各品牌开启 ADB 与桌面还原请见 [安装、ADB 与还原指南](install.md)。欢迎通过 GitHub Issue 的「机型适配反馈」模板补充实测记录；未经实测的条目标 ❓，不代表不能用。

---

## 一、已实测机型

| 品牌 | 机型 / 芯片 / 内存 | Android | 状态 | 实测说明 |
| --- | --- | --- | --- | --- |
| 当贝（投影仪） | DBX5 Pro / MT5879 / ARM64 | 11 | ✅ | 同签名覆盖安装、桌面接管、开机目标、方向键响应与首页 5 分钟当贝屏保均已实测通过 |
| Redmi（手机） | M2004J19C / 约 4GB / ARM64 | 12 | ✅ | 基本界面、浏览器、网页视频全屏（含 Gecko 扩展）、一键清理与安装确认页可用；MIUI 走兼容接管，保留原桌面默认身份并授权「后台弹出界面」，原桌面与 One 往返已实测 |
| 四川天邑（运营商盒子） | TY1608 / 约 1GB / ARMv7 | 4.4.2 | ⚠️ | 首页、设置、基础网页与系统安装确认页通过；系统自带旧 WebView 访问央视频等现代网页会白屏，安装可选的 **Gecko 兼容内核插件**（Firefox ESR 115）后可在 4.4.2 上加载现代网页；尚未完整覆盖冷开机及待机恢复 |

---

## 二、主流品牌适配状态与特性说明

下表列出 OneTV 已在代码中针对性处理或通用支持的品牌。标注 ❓ 的条目表示**已实现适配逻辑，欢迎提交对应型号的完整冷启/待机实测报告**。

| 品牌 / 系统 | 典型包名或系列 | Android | 状态 | 接管方式与已知注意点 |
| --- | --- | --- | --- | --- |
| 小米 / Redmi 电视 | `com.mitv.tvhome`、`com.xiaomi.eetv.litehome`、`com.mitv.tvhome.atv` | 6–14 | ❓ | One 设为默认桌面（HOME 别名）接管，无障碍守护为后备；部分机型电源键待机后会先回到原桌面（见 [#15](https://github.com/MrJelly/OneTV/issues/15)），小米电视 4/4A/4X 安卓 6 见 [#12](https://github.com/MrJelly/OneTV/issues/12)。待机后系统可能自动关闭 ADB |
| TCL / 雷鸟 | `com.tcl.ttvs`、`com.tcl.cyberui` | 8–14 | ❓ | 一键设置时会写入系统 `boot_app_componentname`（必要时含 `boot_app_mode`）实现开机直达 One；**卸载前务必先点「还原原桌面」**。个别固件（如部分 MT5879）可能忽略该启动项 |
| 海信 / VIDAA | `com.hisense.vidaaassistant`、`com.jamdeo.tv.vod`、`com.keylab.speech.view.vidaa` | 8–14 | ❓ | 开启 ADB 接管且系统存在 `persist.vt.use_home_pkg` 时会改写该属性（API 30+ 同步处理开机来源属性）；**卸载前务必先在 One 内点「还原原桌面」**，否则可能影响原厂桌面恢复 |
| 创维 / 酷开 | `com.tianci.system`、`com.coocaa.aigc.home`、`com.tianci.movieplatform`、`com.skyworth.panasonichome` | 7–14 | ❓ | 一键授权时自动通过 `skyresource` 放行自启与后台策略，并自动规避音量键无障碍拦截冲突 |
| 当贝（投影 / 盒子） | `com.cos.launcher`、`com.dangbei.tvlauncher` | 9–14 | ✅ / ❓ | 待机期间自动让出无障碍守护，防止待机异常；首页闲置 5 分钟可正常触发系统屏保（DBX5 Pro 已实测） |
| 极米（XGIMI） | `com.xgimi.xgimiframeworkui`、`com.xgimi.framework` | 9–14 | ❓ | 已识别极米自定义 `ResolverActivity` 桌面选择框，并为部分 Android 9 固件提供解锁前黑屏兜底；若出现开机黑屏，请记录开机动画结束时间与解锁状态 |
| 坚果（JMGO） | `com.jmgo.tv` | 9–14 | ❓ | 已识别 `AmlogicTvActivity` 信号源界面与 `persist.sys.boot.source`，避免与开机直达 HDMI 信号源冲突 |
| 索尼 / 飞利浦 / 原生 Android TV / Google TV | Nvidia Shield、Chromecast with Google TV 等 | 5.0+ | ❓ | 标准 Android TV 机制，设为默认桌面即可；无需厂商特殊属性 |
| 华为智慧屏 / 荣耀智慧屏 | HarmonyOS | 9–12（兼容层） | ❓ | 需开启开发者模式与 ADB/网络调试；部分固件严格限制第三方设为默认桌面，依赖无障碍守护 |
| 长虹 / 康佳 / 乐视 | `com.changhong.*`、`com.stv.deskplatform` 等 | 4.4–12 | ❓ | 已收录部分原厂跳板桌面包名；老机型内存紧张时建议关闭多余后台应用 |
| 三大运营商机顶盒 | 魔百盒、华为悦盒、中兴 B860A、创维 E900、天邑等 | 4.4–11 | ⚠️ / ❓ | 最低支持 **Android 4.4 / 1GB RAM**；难点主要在运营商锁死 ADB 与第三方安装。解锁安装后可作为极简桌面使用 |
| Amazon Fire TV | Fire OS 5+ | 5.0+ | ❓ | 依赖无障碍守护与 ADB 授权；部分新版 Fire OS 对默认 Launcher 限制较严 |

---

## 三、桌面入口、ADB 保持与卸载前必读

1. **默认不抢桌面**：One 的「桌面」入口默认关闭，只有在点击「一键设置桌面」时才会启用，刚装好时不会干扰原系统。
2. **绝不禁用原厂桌面**：OneTV 不会执行 `pm disable` 或卸载原厂桌面。绝大多数普通安卓电视、小米、创维/酷开、当贝、极米与老盒子，**直接卸载 OneTV 也能自动退回原厂桌面**。
3. **海信 / VIDAA 与 TCL / 雷鸟卸载前务必先还原**：
   - 海信/VIDAA 接管期间会改写系统属性 `persist.vt.use_home_pkg`（及开机来源属性）；
   - TCL/雷鸟接管期间会改写 `boot_app_componentname`；
   - 这两类机型**卸载前务必先在 OneTV 内点击「还原原桌面」**，确保系统属性与开机启动项已恢复原值后再卸载。若点击还原时提示 ADB 不可用，请先重新开启 ADB 后再点一次。
   - 若已误卸载或无法进入 OneTV，新版已将厂商原值同步备份至系统全局设置（`onetv_vt_home_previous` / `onetv_boot_previous` 等），可按 [安装、ADB 与还原指南](install.md#五通过-adb-还原桌面) 或运行 `scripts/restore-desktop.ps1` 通过 ADB 恢复。
4. **MIUI 手机兼容接管**：保留原桌面默认身份，改由无障碍守护接管 HOME 并拉起 One。MIUI 手机会自动配置「后台弹出界面」权限（无法自动授权时会跳转 MIUI 权限页）。
5. **ADB 按需保持**：接管期间，若固件（如小米待机后）关闭了 ADB，One 会在需要时利用已取得的授权重新打开；点击「还原原桌面」后不再保持。

---

## 四、桌面接管验收清单（欢迎反馈）

提交适配反馈时，建议记录**设备型号、Android 版本、固件版本、OneTV 版本**，并分别测试冷开机与待机唤醒：

| 场景 | 验收点 |
| --- | --- |
| 从其他应用按 HOME | 最终进入 One，并记录是否先闪过原桌面、是否停在桌面选择框 |
| 冷关机后开机 | 记录第一屏画面、从开机到 One 出现的耗时，以及之后是否被原桌面拉回 |
| 短按电源待机并唤醒 | 遥控器能正常待机和唤醒，返回桌面的行为符合预期 |
| 从 One 打开原桌面 | 原桌面是否保持在前台，直到用户主动按 HOME 返回 One |
| 还原原桌面后重启 | HOME 与冷开机是否均回到原桌面，已改动的厂商配置是否已读回确认 |

遇到异常时，请在 OneTV 的 **「桌面接管诊断」** 中复制诊断报告附在 Issue 里。重点关注：用户是否解锁、无障碍是否已授权且已绑定、HOME 默认解析、原桌面候选与固件配置备份。海信 VIDAA 请分别记录主页键与冷启动表现；极米如遇黑屏，请记下开机动画结束时间、屏幕亮灭状态及解锁前后表现。
