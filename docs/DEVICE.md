# 真机连接与性能测试

## 连接手机

**方式 A：USB + SSH 反向隧道（开发机为远程 Linux 时）**
1. 手机 USB 连电脑并确保 `adb devices` 可见。
2. 电脑运行：`adb start-server; ssh -N -R 5037:127.0.0.1:5037 <用户>@<开发机>`（保持窗口不关）。

**方式 B：无线调试 + Tailscale**
1. 手机与开发机接入同一 Tailscale 网络，手机开启「开发者选项 → 无线调试」。
2. 开发机运行：`adb pair <手机IP>:<配对端口> <配对码>; adb connect <手机IP>:<调试端口>`（息屏或切网后端口可能变化）。

**小米 / HyperOS 额外开关**
- 开启「USB 调试（安全设置）」（否则 adb 装包和模拟点击会被拒）。
- 可开「显示刷新率」确认 120Hz 生效。

## 性能脚本

```bash
scripts/perf.sh install      # 安装 release 包
scripts/perf.sh bench        # 冷启动 / 列表滚动 / 阅读翻页帧时间
scripts/perf.sh profile      # 生成 Baseline Profile（Android 13+）
scripts/perf.sh trace 10     # 抓 10 秒 Perfetto trace
```

不便连接电脑时：装 release 包后在 App 的「设置 → 手感与性能」点“重新统计”，正常使用后截图帧统计即可。
