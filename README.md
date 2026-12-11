# oppo-oneplus-hyperos-pencil-fix

在 HyperOS 上为 OPPO Pad 4 Pro 和一加平板 2 Pro 启用原装手写笔的 KernelSU 模块。笔离开磁吸位时，模块切换到 120 Hz 并启用对应的面板笔模式。吸回后恢复原刷新率。亮屏时吸回已配对的笔，模块尝试读取 BLE 电量并显示一条系统 Toast。

## 兼容范围

模块的系统版本门槛为 HyperOS 4 及以上。脚本优先读取 `ro.mi.os.version.name`，该属性为空时读取 `ro.build.version.incremental`。目前已实测 `OS4.0.6.0.XPYCNXM`，其他构建需分别验证面板模式与刷新率切换。

| 手写笔 | 支持的平板项目号 | 说明 |
| --- | --- | --- |
| OPPO Pencil 2 | OPPO Pad 4 Pro（`24924`）、一加平板 2 Pro（`24926`） | 使用面板模式 `5` |
| 一加智能手写笔 Pro（`OnePlus Pencil Pro`） | 一加平板 2 Pro（`24926`） | 支持磁吸配对，面板模式 `2` 已实测书写、压感、倾斜和悬停 |
| 一加智能手写笔（`OnePlus Pencil`，固件族 `4D45`） | 一加平板 2 Pro（`24926`） | 1.3.0 新增。固件 `4D45.04.00.0B`，面板模式 `5` 已实测书写、8192 级压感、倾斜和悬停 |

## 1.3.0 兼容性修复

1.2.2 在一加平板 2 Pro + `OnePlus Pencil`（非 Pro）上完全不生效，逐层排查后是三处硬编码 + 一处移植包缺陷：

1. **笔名硬编码**。脚本只匹配 `OnePlus Pencil Pro Mouse` / `OnePlus Pencil Pro Keyboard`，Java 侧比较 `OnePlus Pencil Pro`。这块笔的 HID 名是 `OnePlus Pencil`，没有 `Mouse`/`Keyboard` 后缀，因此每一轮都判定为"别的蓝牙设备"而退出。现改为：名字含 `pencil`（不区分大小写）即接受，地址改从 `/proc/bus/input/devices` 的 `U: Uniq=` 读取。
2. **固件号比较失败**。这块笔对 `2c0601` 回的是可打印字符串 `4D45.04.00.0B`，旧代码把原始字节直接和 `4d4504` / `4d4503` 比对，必然不相等，`ready` 永远是 0，于是永远不写面板笔模式。现改为按固件族前缀 `4d45` 判定，并把字符串归一化成 `4d4504000b`（`4d4503*` → 面板模式 `2`，其余 → `5`）。
3. **依赖 dock→undock 那一次跳变**。旧逻辑只在 `previous == 1 && 当前未插` 时补发 `ENABLE_PENCIL`，一旦链路在错误状态下建立就再也补不上。现改为每次 GATT 建链都发一次 `2c90010101`。
4. **CPS8601 在移植包上不可用**。这块板子的无线笔充电 IC 每 2 秒刷一次 `i2c read error`，`present` 会在 0/1 之间抖动、`tx_current` 恒为 -1/0。旧逻辑拿它判 dock，会在书写过程中把面板笔模式关掉。现改为用"笔的 HID/BLE 是否还在"判 dock：链接在即视为使用中，断开连续 5 个循环（约 10 秒）才算吸回。OPPO Pencil 2 的原机 IC 正常，仍沿用 `present`。

另外加了面板笔模式的回读自愈（读到 0 或与目标不符就重写一次），避免息屏/切刷新率后掉模式。

## 1.3.2 磁吸电量提示

一加手写笔吸回后可能继续保持蓝牙连接。电量提示现在可以在连续两次检测到磁吸且充电电流为正时触发，同一次吸附只提示一次。连续两次检测到取下后，模块才会准备下一次提示。对于未检测到有效充电信号的平板，电量提示仍可由 HID 断开触发。OPPO Pencil 2 的提示仍使用 `present`。

## 1.3.3 首次蓝牙配对

重置系统或首次使用时，即使还没有手写笔 HID 记录，只要磁吸状态 `present` 为 1 且平板提供了有效的 `ble_mac_addr`，模块就会自动请求 BLE 配对。配对失败后，笔仍保持吸附时，服务会等待至少 15 秒再试。

## 安装与验证

1. 按下方命令打包 ZIP，在 KernelSU 管理器中安装模块并重启。
2. 首次使用或重置系统后，打开平板蓝牙，把手写笔吸到充电位。若系统弹出配对确认框，确认后取下试写。
3. 如需查看配对、离座和电量提示的日志，运行 `adb logcat -s OppoPencilFix OppoPencilBle OppoPencilBattery`。

## 打包

在项目根目录执行。安装所用的 `pencil-bond.jar` 已随项目提供。

```sh
python -m zipfile -c oppo-oneplus-hyperos-pencil-fix.zip module.prop service.sh skip_mount pencil-bond.jar
```

修改 `PencilBond.java` 后，可用 JDK 17 或更新版本、Android SDK API 36 的 `android.jar` 和 SDK Build Tools 的 `d8` 重建助手。以下命令在 Bash 中运行，`ANDROID_JAR` 指向 SDK 的 `platforms/android-36/android.jar`，`d8` 需在 `PATH` 中。

```bash
mkdir -p build/classes build/dex
javac --release 17 -encoding UTF-8 -cp "$ANDROID_JAR" -d build/classes PencilBond.java
d8 --lib "$ANDROID_JAR" --min-api 34 --output build/dex build/classes/*.class
jar --create --no-manifest --file pencil-bond.jar -C build/dex classes.dex
```

原版 OPPO Pencil 2 模块由 Canary233 编写。
