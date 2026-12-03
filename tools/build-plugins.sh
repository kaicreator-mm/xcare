#!/usr/bin/env bash
# 构建全部采集插件,签名后放进宿主的 assets(宿主首次运行时会把它们安装进来)。
#
# 用法: bash tools/build-plugins.sh
# 环境变量 JAVA_HOME 需指向 JDK 17。
#
# 改了某个插件源码后:把下表里它的版本号 +1,再跑本脚本、重新构建宿主。
# 想给已装的宿主下发新插件:把生成的 .spk 发布到服务器即可(服务器只下发比设备上更新的版本)。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
JAVA="${JAVA_HOME:?请先把 JAVA_HOME 指向 JDK 17}/bin/java"
KEY="signing/plugin-signing.key"
OUT="app/src/main/assets/plugins"

[ -f "$KEY" ] || { echo "缺少插件签名私钥 $KEY(首次用 java tools/PluginTool.java keygen signing 生成)"; exit 1; }

# 插件名  版本  采集器实现类
# compat-0.2.0 分支:必须与线上实际下发版本一致——0.2.0 设备当前运行 location v4
# (AdaptiveLocationCollector,插件自调度版;v3 因 Android13 receiver 导出标志缺陷被回滚,勿回退)
PLUGINS=(
  "location 100 com.kaicreator.location.plugin.location.AdaptiveLocationCollector"
  "device   1 com.kaicreator.location.plugin.device.DeviceCollector"
  "cellwifi 1 com.kaicreator.location.plugin.cellwifi.CellWifiCollector"
  "sensor   1 com.kaicreator.location.plugin.sensor.SensorCollector"
  "apps     1 com.kaicreator.location.plugin.apps.AppsCollector"
)

TASKS=()
for row in "${PLUGINS[@]}"; do TASKS+=(":plugin-${row%% *}:assembleDebug"); done
echo "==> gradle ${TASKS[*]}"
./gradlew "${TASKS[@]}" -q

mkdir -p "$OUT"
rm -f "$OUT"/*.spk
for row in "${PLUGINS[@]}"; do
  read -r name version cls <<<"$row"
  "$JAVA" tools/PluginTool.java pack \
    "plugin-$name/build/outputs/apk/debug/plugin-$name-debug.apk" \
    "$name" "$version" "$cls" "$OUT/$name-v$version.spk" "$KEY"
done
echo "==> done: $(ls "$OUT" | tr '\n' ' ')"
