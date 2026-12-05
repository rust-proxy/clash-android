# Clash Android

Clash Android 是基于 clash-rs 的 Android 代理客户端，支持 Android 7.0（API 24）及以上版本。VPN 模式支持分应用代理。安装 KernelSU 模块后，可用 TPROXY 代理设备的 TCP 和 UDP 流量，并保留系统 VPN 槽位。

## 下载

按设备架构选择 `arm64-v8a`、`armeabi-v7a` 或 `x86_64` 的 APK，也可以安装包含三种架构的通用包。[下载 APK](https://github.com/rust-proxy/clash-android/releases)

## VPN 快速上手

1. 在「配置」页导入本地文件或订阅链接，然后激活该配置。
2. 回到首页启动代理。首次启动时，按系统提示授予 VPN 连接权限。
3. 如需指定哪些应用走代理，在设置中配置分应用代理。

配置可以随时切换，订阅可以手动更新。也可以通过 LocalSend 在局域网分享配置和订阅链接。

运行后可以切换节点、批量测速，查看流量、内存和活跃连接。连接详情显示命中的规则和代理链。应用支持深色模式、界面缩放，以及稳定版和测试版的应用内更新。

## KernelSU TPROXY

1. 先停止当前代理，然后进入「设置 → 代理模式」选择 KernelSU TPROXY。
2. 点击「安装或更新模块」，在 KernelSU 管理器中确认安装，并在「超级用户」里为 Clash Android 授予权限。
3. 返回首页启动代理。从最近任务划掉或强行停止 App 后，代理仍会运行。要停止代理并清理规则，请重新打开 App，点击首页的停止按钮。

### DNS、IPv6 与 fwmark 说明

- 「接管系统 DNS」默认将非回环单播的 TCP/UDP 53 流量交给 Clash DNS。严格私人 DNS 和应用内 DoH 走各自的加密通道。
- 关闭 IPv6 时，TPROXY 会阻断普通应用的对外 IPv6 流量，IPv4 仍由 Clash 处理。停止代理后会移除阻断规则。启用 IPv6 需要系统内核支持 IPv6 TPROXY。
- 模块占用 fwmark 第 28 位（`0x10000000`）。请确保系统和其他模块未占用该位，并为出站 `routing-mark` 避开该位。
- 运行统计与网络诊断可在 KernelSU 管理器的模块 WebUI 中查看。

## 截图

<img src="docs/screenshots/overview-running.png" width="230" alt="VPN 运行总览"> <img src="docs/screenshots/proxy-group.png" width="230" alt="代理组节点选择">

[深色模式](docs/screenshots/overview-dark.png) · [宽屏总览](docs/screenshots/overview-wide.png) · [界面缩放](docs/screenshots/ui-scale.png)

## 开发

源码构建需要 JDK 25、Android SDK 和指定版本的 NDK。SDK 与 NDK 版本分别记录在 [Android 构建配置](app/build.gradle.kts) 和 [Gradle 属性](gradle.properties) 中。

为 Rust 安装 `aarch64-linux-android`、`armv7-linux-androideabi` 和 `x86_64-linux-android` 三个目标，并准备 `cargo-ndk`、`just` 和 Node.js 22.12+（含 npm）。生成绑定还需要 `sh`。

| 命令 | 用途 |
| --- | --- |
| `just generate-bindings` | 每次修改 Rust 后更新 Kotlin 绑定 |
| `just phone` | 构建仅含 `arm64-v8a` 的 Debug APK |
| `just build` | 构建三架构 Debug APK（Windows 可用 `.\gradlew.bat :app:assembleDebug`） |
| `just module` | 生成三架构模块包 `build/kernelsu/clash-android-tproxy.zip` |

生成绑定、构建 APK 和打包 KernelSU 模块时，Rust 产物都会写入 Cargo 配置的 target 目录。可在 `.cargo/config.toml` 中设置 `build.target-dir`，或通过环境变量 `CARGO_TARGET_DIR` 临时覆盖。

页面、服务和原生传输的状态转换及回归测试入口见 [应用状态与业务边界](docs/state-and-business-boundaries.md)。

### 模拟器流量测试（Android 10+）

`just test-emulator` 在本地构建调试 APK 和 KernelSU 模块，启动一次只读的模拟器，依次测试 VPN / TPROXY、IPv6 开关和 Fake-IP 开关的全部 8 种组合。测试前后会在停止代理的状态下校验 IPv4 和 IPv6 回显。逐组结果保存在 `build/emulator-tests/<运行目录>/results.json`，同目录包含宿主机的 TCP、UDP 回显记录。任一组合失败时命令返回非零状态。

运行需要项目的 Android 构建环境、`just`、`uv` 和一个 API 35 KernelSU 测试 AVD。AVD 需要支持 `adb shell su 0`，并预先向调试包 `rs.clash.android.dev` 授予 root，能通过 `10.0.2.2` 和 `fec0::2` 访问宿主机，并能解析和连接 `example.com:443`。默认使用 `ClashKsu35` 和 `~/.android/ksu-clash-api35/ramdisk-ksu.img`，可用 `CLASH_TEST_AVD`、`CLASH_TEST_RAMDISK` 指定匹配的 AVD 和 ramdisk。命令会在宿主机的两个回环地址上启动端口为 `39007` 的回显服务，并在结束后关闭服务和测试模拟器。

GitHub Actions 在 PR 和主分支构建中将同一次构建的调试 APK 和模块交给独立的 Ubuntu runner。它创建一次性的 API 35 KernelSU AVD，执行 `just test-emulator --prebuilt`。八组测试全部通过后，可在该次运行的 Artifacts 中下载 `emulator-report-<SHA>-<attempt>`，其中包含 `results.json`。在 `main` 上，CI 随后才更新 `latest` 预发布。任一组测试失败时，上一版仍可下载。

要在 runner 上交互排查，用 `gh run rerun <run-id> --job <emulator-job-id> --debug` 重跑模拟器作业。从 `Open Upterm for a debug re-run` 步骤复制 SSH 命令，使用 GitHub 账号已登记公钥对应的私钥连接。普通步骤结束后，Upterm 最多等待 15 分钟供调试者接入。

在已安装 `traffic-test` 调试 APK 和 androidTest APK 的设备上，也可以单独运行探针：

```sh
adb -s <serial> shell am instrument -w -r -e class rs.clash.traffictest.TrafficProbeTest rs.clash.traffictest.test/androidx.test.runner.AndroidJUnitRunner
```

`INSTRUMENTATION_STATUS: probes=` 后是单行 JSON。每个探针返回耗时以及结果值或错误；八组组合各自的通过条件由宿主脚本判定。可用 `-e v4`、`-e v6`、`-e port` 指定回显目标，`-e domain`、`-e range6` 指定 DNS/TLS 域名和预期 IPv6 地址池。

手动测试：

1. 在宿主机运行 `python traffic-test/echo_server.py`，并通过 `.\gradlew.bat :traffic-test:installDebug` 安装「流量测试」。
2. 先关闭代理，以默认目标 `10.0.2.2:39007` 测试 TCP、UDP 和系统 DNS。
3. 将「流量测试」纳入代理范围，启动代理后再次测试。
4. 验证远端节点时，将目标改为该节点可达的回显服务，结合请求编号、来源地址和 Clash 日志确认实际路径。

测试 TPROXY 的 IPv6 阻断时，在宿主机另开终端运行 `python traffic-test/echo_server.py --bind ::1`。在支持宿主别名 `fec0::2` 的模拟器上，先停止代理，用「流量测试」确认该地址的 TCP 和 UDP 均能回显。关闭「启用 IPv6」并启动 TPROXY 后，两项均应失败，IPv4 目标 `10.0.2.2` 的两项仍应通过。停止代理后，IPv6 回显应恢复。

测试 VPN 的 IPv6 Fake-IP 时，在设置中打开「启用 IPv6」和「启用 Fake IP」，并将配置中的 `dns.fake-ip-range6` 与「流量测试」中的预期 IPv6 网段设为同一地址池，例如 `fdfe:dcba:9876::1/64`。探针通过时会显示分配的 IPv6 地址和协商的 TLS 版本。

图标 *wind* 来自 [loading.io](https://loading.io/icon/to8zzb)。
