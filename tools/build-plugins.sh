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
# location v5 = 被动采集器:自适应调度已收回 0.3.0 宿主,插件只负责取位;
# 服务器上的 location v4 仅供 0.2.0 兼容线,不要对 0.3.0 设备做 v4→v5 之外的降级下发。
PLUGINS=(
  "location 5 com.kaicreator.location.plugin.location.LocationCollector"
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
