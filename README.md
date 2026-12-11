# Muse 真机测试桥（Muse Device Test Bridge）

一个装在安卓手机上的原生测试桥：无障碍手势注入 + Shizuku / Shell + 本地 HTTP 控制服务，让 AI（Muse）在真机上跑测试——点按、滑动、长按、截屏、读界面层级、跑脚本、导报告。网页工作台做不到往别的 App 里点按，这个 App 就是补这块的。

## ⚠️ 从 v0.1.0 升级：必须先卸载旧版

**v0.1.1 起，debug APK 用仓库里提交的固定 debug keystore 签名（`keystore/debug.keystore`，标准 debug 凭证，有效期至 2056）。** v0.1.0 的包是 CI 临时 keystore 签的，每次构建签名都不同——这正是 Shizuku / Magisk 里授权会"消失"的原因：授权是按（包名 + 签名）记的，签名一变，旧授权就对不上号了。

所以：**装 v0.1.1 之前，先把旧的「Muse 测试桥」卸载掉**（Android 会拒绝签名不一致的覆盖安装）。装好新版后，Shizuku / root 只需授权一次，之后更新都会沿用同一个签名，授权不再消失。

新签名证书 SHA-256 指纹：`81:42:C0:0E:50:E2:22:E3:4A:39:43:A9:4B:07:28:37:B0:50:D6:A6:01:C9:E2:E9:97:3C:0A:09:E2:7A:B5:E0`（`keytool -list -v -keystore keystore/debug.keystore` 可查）。这是 debug 专用 keystore（公开的 well-known 凭证），不是发布密钥。

## 安装

1. 从 GitHub Actions 下载 debug APK（artifact `muse-device-bridge-debug`），安装到手机。**如果装过 v0.1.0，先卸载旧版（见上）。**
2. 打开 App，点「打开无障碍设置」，开启 **Muse 测试桥**（没有它，手势注入不可用）。
3. （可选但推荐）装 [Shizuku](https://shizuku.rikka.app/) 并用无线调试激活，然后在桥 App 里点「请求 Shizuku 授权」。有 Shizuku 才能跑 ADB 级命令（`screencap`、`svc`、`settings put`、`am` 等）；没有它就只有普通 `sh`，权限有限。
4. （可选）点「启动屏幕录制」作为截图备用通道（没有 Shizuku/root 时截屏走它）。
5. 点「启动服务」，用本机浏览器打开控制页（或扫二维码）。

## 权限诊断

主界面新增「权限诊断」区：无障碍 / Shizuku / Root / 屏幕录制各一项，写明状态、执行的检查、原始结果。点「重新检测」全部重测；点「测试 Root」单独跑 `su -c id`（10 秒超时），把 stdout/stderr/exitCode 原样显示出来。

Shizuku 现在分四种状态显示，不再只有一个"未运行"：

| 显示 | 含义 / 做法 |
| --- | --- |
| 未安装 | 没装 Shizuku App，点「打开 Shizuku」会跳应用商店页面 |
| 已安装但未运行 | 装了、服务没起来：点「打开 Shizuku」，在 Shizuku 里点「启动」（无线调试激活**重启手机后会失效**，需重新启动） |
| 运行中，未授权 | 服务在跑、还没给本 App 授权：点「请求 Shizuku 授权」 |
| 已授权 ✓ | 正常 |

如果之前在 Shizuku 里授权过、后来找不到了：八成是旧版签名变了（见上节），卸载重装 v0.1.1、授权一次即可；之后不会再丢。

Root 检测不再缓存"无"的结果：以前第一次检测失败会一直记成无，即使后来授权了也还是显示无。现在每次打开页面都会重测，授权后点「重新检测」或「测试 Root」就能看到 uid=0 的原始输出。

控制页也有对应的 `GET /diagnostics` 接口（JSON，见下表）。

## 控制页

- 本机：`http://127.0.0.1:8080/?token=xxxx`（端口若被占会自动顺延到 8090，token 在主界面显示）
- 同一 Wi-Fi 的电脑/手机：主界面显示的局域网地址 + token
- 控制页功能：状态卡片、实时截图（2 秒自动刷新，点图按坐标点按）、点按/滑动/长按/按键、按文字点按、输入文字、脚本选择 + 运行、Shell 执行、日志

## REST API（都要带 token：`?token=xxxx` 或头 `X-Bridge-Token`）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/status` | 无障碍/Shizuku/root/屏幕/版本（Shizuku 含 installed/running/state 三态） |
| GET | `/diagnostics` | 每项权限的状态 + 执行的检查 + 原始结果（JSON） |
| GET | `/screenshot` | PNG（头 `X-Shot-Source` 说明来源） |
| GET | `/ui` | 界面层级 JSON |
| POST | `/tap` `{x,y}` | 点按 |
| POST | `/swipe` `{x1,y1,x2,y2,durationMs}` | 滑动 |
| POST | `/longpress` `{x,y}` | 长按 |
| POST | `/key` `{key: back\|home\|recents}` | 按键 |
| POST | `/input` `{text}` | 向聚焦输入框输文字 |
| POST | `/find` `{text\|contentDescription\|resourceId}` | 查找并点按 |
| POST | `/shell` `{cmd, timeoutMs}` | 执行一条 shell 命令，返回 stdout/stderr/exitCode/tier |
| POST | `/launch` `{package, action?, uri?}` | 启动 App（包名直启走 monkey，深链走 am） |
| POST | `/kill` `{package}` | 强行停止 App |
| GET | `/scripts` | 内置脚本列表 |
| POST | `/run` `{scriptId}` 或 `{steps:[...]}` | 顺序执行，返回报告 `{runId, passed, failed, steps[]}` |
| GET | `/report/{runId}` | 取某次运行的报告 |
| GET | `/log` | 最近日志 |

## 脚本格式（`app/src/main/assets/scripts/*.json`）

```json
{
  "id": "smoke",
  "name": "冒烟测试",
  "description": "…",
  "steps": [
    { "type": "tap", "x": 540, "y": 1200, "name": "点按" },
    { "type": "swipe", "x1": 540, "y1": 1800, "x2": 540, "y2": 600, "durationMs": 400 },
    { "type": "longpress", "x": 540, "y": 1200 },
    { "type": "key", "key": "back" },
    { "type": "input", "text": "hello" },
    { "type": "findTap", "text": "设置" },
    { "type": "launch", "package": "app.zichuan.assistant" },
    { "type": "kill", "package": "app.zichuan.assistant" },
    { "type": "shell", "cmd": "dumpsys activity top | head -20", "timeoutMs": 15000 },
    { "type": "wait", "ms": 1000 },
    { "type": "screenshot" },
    { "type": "dump" },
    { "type": "assertText", "text": "Mascot" },
    { "type": "assertPackage", "package": "app.zichuan.assistant" },
    { "type": "scroll", "direction": "forward" }
  ]
}
```

步骤可带 `"enabled": false` 跳过、`"name"` 用于报告。加新用例只需加一个 JSON 文件，不用改代码。

内置脚本：`m3-2a-baseline`（知川助手 M3.2-A 基线，30 步）、`m3-2a-export-trace`（只导 Trace）、`gestures`（通用手势）、`system`（系统级：Wi-Fi/字体/旋转/杀进程/logcat）、`smoke`（快速自检）。

M3.2-A 脚本里的拖动坐标是占位值（按 1080×2400 屏幕估的），真机上先截屏确认双子位置再改；Mascot Lab 入口用 findTap 按文字找，不硬编码 deep link。

## 诚实说明（限制）

- 手势注入必须开无障碍服务「Muse 测试桥」；没开就只能跑 shell/截屏类步骤。
- `screencap`、`svc`、`settings put`、`am force-stop` 等 ADB 级命令需要 Shizuku 或 root；普通 `sh` 下很多会失败，报告里会标出来。
- 网页本身仍然不能往别的 App 里点按——点按能力来自这个原生 App 的无障碍服务，不是浏览器。
- 服务绑 0.0.0.0（本机 + 局域网都能连），靠 8 位随机 token 鉴权；token 每次启动服务时生成，别公开分享控制页地址。
- 没有真机/模拟器时无法验证手势行为；CI 只验证编译与打包。
