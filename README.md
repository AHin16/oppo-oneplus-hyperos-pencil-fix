# oppo-oneplus-hyperos-pencil-fix

在 HyperOS 上为 OPPO Pad 4 Pro 和一加平板 2 Pro 启用原装手写笔的 KernelSU 模块。笔离开磁吸位时，模块切换到 120 Hz 并启用对应的面板笔模式。吸回后恢复原刷新率。亮屏时吸回已配对的笔，模块尝试读取 BLE 电量并显示一条系统 Toast。

## 兼容范围

模块的系统版本门槛为 HyperOS 4 及以上。脚本优先读取 `ro.mi.os.version.name`，该属性为空时读取 `ro.build.version.incremental`。目前已实测 `OS4.0.6.0.XPYCNXM`，其他构建需分别验证面板模式与刷新率切换。

| 手写笔 | 支持的平板项目号 | 说明 |
| --- | --- | --- |
| OPPO Pencil 2 | OPPO Pad 4 Pro（`24924`）、一加平板 2 Pro（`24926`） | 沿用原模块的已配对路径和面板模式 `5` |
| 一加智能手写笔 Pro（`OnePlus Pencil Pro`） | 一加平板 2 Pro（`24926`） | 支持磁吸配对，面板模式 `2` 已实测书写、压感、倾斜和悬停 |

## 安装与验证

1. 按下方命令打包 ZIP，在 KernelSU 管理器中安装模块并重启。
2. 一加智能手写笔 Pro 首次使用时，先把笔吸到充电位，待平板完成 BLE 配对后取下试写。OPPO Pencil 2 需要先在系统中完成配对。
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
