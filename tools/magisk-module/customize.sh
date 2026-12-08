# MicMask 系统权限模块安装脚本（Magisk / KernelSU / APatch 管理器里刷入时执行）
#
# 2.0 起同一个模块（id 仍是 micmask_privapp，覆盖升级）还带「进程内供音」：Zygisk loader + 后端，
# 共享通道 /dev/micmask 由 post-fs-data.sh 建，SELinux 规则见 sepolicy.rule。
#
# 做的事：把「当前已安装的 MicMask」的 APK 复制成 /product/priv-app/MicMask（系统特权应用），
# 再由 etc/permissions 下的 privapp-permissions 授予 MODIFY_AUDIO_ROUTING、CAPTURE_AUDIO_OUTPUT。
# 模块 zip 里不带 APK：始终复制手机上已装的那一份，保证签名一致（签名不一致开机时系统会清掉 App 数据）。
# 目录结构参照 VirtuMic systemless-overlay-module（MIT，见仓库 NOTICE.md）。

PKG=com.taocrypt.micmask

ui_print "- MicMask 系统权限模块"

if [ "$API" -lt 29 ]; then
  abort "! 需要 Android 10 及以上（当前 API $API）"
fi

APKS=$(pm path $PKG 2>/dev/null | sed 's/^package://')
if [ -z "$APKS" ]; then
  abort "! 没找到已安装的 MicMask：请先正常安装 App，再刷本模块"
fi
VER=$(dumpsys package $PKG 2>/dev/null | grep -m1 versionName | sed 's/.*versionName=//')
ui_print "- 已安装 MicMask $VER"

# 有独立 /product 分区（或 /system/product）就放 product，否则放 system
if [ -d /product/priv-app ] || [ -d /system/product/priv-app ]; then
  PART=system/product
else
  PART=system
  mkdir -p $MODPATH/system/etc
  mv $MODPATH/system/product/etc/permissions $MODPATH/system/etc/permissions
  mv $MODPATH/system/product/etc/sysconfig $MODPATH/system/etc/sysconfig
  rm -rf $MODPATH/system/product
fi
DIR=$MODPATH/$PART/priv-app/MicMask
rm -rf $DIR; mkdir -p $DIR

for p in $APKS; do
  n=$(basename $p)
  [ "$n" = "base.apk" ] && n=MicMask.apk
  cp -f "$p" "$DIR/$n" || abort "! 复制 $p 失败"
  ui_print "- 复制 $p → $PART/priv-app/MicMask/$n"
done

# 系统应用不会自动解压原生库：解到 lib/<arch>，仅在「卸载更新」回到这份系统副本时用得上
X=$TMPDIR/micmask_lib; rm -rf $X; mkdir -p $X
for apk in $DIR/*.apk; do unzip -o -q "$apk" 'lib/*' -d $X 2>/dev/null; done
for pair in arm64-v8a:arm64 armeabi-v7a:arm x86_64:x86_64 x86:x86; do
  src=${pair%%:*}; dst=${pair##*:}
  if [ -d "$X/lib/$src" ]; then mkdir -p $DIR/lib/$dst; cp -f $X/lib/$src/*.so $DIR/lib/$dst/; fi
done
rm -rf $X

# ---- privapp 白名单：按「已装 APK 实际申请的特权权限」生成（2.1.4 起）
# 申请的权限（dumpsys package 的 requested permissions 段）∩ 系统里保护级别含 privileged 的权限（pm list permissions -f），
# 再并上原静态 XML 的三项（系统没定义的权限会被忽略，多写无害）。任何一步取不到 → 保留 zip 里的静态 XML。
# 以后 App 新增特权权限、或系统副本与 XML 不同步，都不会再出现 enforce 违规（ro.control_privapp_permissions=enforce 时会卡开机）。
PXML=$(ls $MODPATH/$PART/etc/permissions/privapp-permissions-com.taocrypt.micmask.xml 2>/dev/null)
[ -n "$PXML" ] || PXML=$(ls $MODPATH/system/etc/permissions/privapp-permissions-com.taocrypt.micmask.xml 2>/dev/null)
STATIC_PERMS="android.permission.MODIFY_AUDIO_ROUTING
android.permission.CAPTURE_AUDIO_OUTPUT
android.permission.BYPASS_CONCURRENT_RECORD_AUDIO_RESTRICTION"
REQ=$(dumpsys package $PKG 2>/dev/null | awk '
  /^ *requested permissions:/ { if (done) exit; f=1; next }
  f && /^ *[A-Za-z ]+:$/ { f=0; done=1; next }
  f && /^ *[A-Za-z0-9_.]+(:.*)?$/ { x=$1; sub(/:.*/, "", x); if (x ~ /\./) print x }
' | sort -u)
PRIV=$(pm list permissions -f 2>/dev/null | awk '
  /^\+ permission:/ { p=$0; sub(/^\+ permission:/, "", p); next }
  /protectionLevel:/ && p != "" { if ($0 ~ /privileged/) print p; p="" }
' | sort -u)
GEN=""
if [ -n "$REQ" ] && [ -n "$PRIV" ]; then
  GEN=$(printf '%s\n%s\n' "$REQ" "$PRIV" | sort | uniq -d)
fi
if [ -n "$PXML" ] && [ -n "$GEN" ]; then
  ALL=$(printf '%s\n%s\n' "$GEN" "$STATIC_PERMS" | sed '/^$/d' | sort -u)
  { echo '<?xml version="1.0" encoding="utf-8"?>'
    echo '<!-- 刷入时按已装 MicMask 实际申请的特权权限生成（customize.sh），并含静态三项 -->'
    echo '<permissions>'
    echo '    <privapp-permissions package="com.taocrypt.micmask">'
    echo "$ALL" | sed 's|.*|        <permission name="&"/>|'
    echo '    </privapp-permissions>'
    echo '</permissions>'; } > $PXML.gen && mv -f $PXML.gen $PXML
  ui_print "- privapp 白名单：按已装 App 申请的特权权限生成，共 $(echo "$ALL" | grep -c .) 项"
  echo "$GEN" | sed 's/^/-   /' | while read -r l; do ui_print "$l"; done
else
  ui_print "- privapp 白名单：没取到已装 App 的特权权限，使用内置的静态清单（3 项）"
fi
ui_print "- ro.control_privapp_permissions=$(getprop ro.control_privapp_permissions)"

set_perm_recursive $MODPATH/system 0 0 0755 0644

# ---- 进程内供音（Zygisk）：只有 arm64 包里带 zygisk/arm64-v8a.so
if [ -f $MODPATH/zygisk/arm64-v8a.so ]; then
  if [ "$ARCH" != "arm64" ]; then
    ui_print "- 当前 CPU 架构 $ARCH：进程内供音只支持 arm64，已移除 Zygisk 部分（系统权限模式不受影响）"
    rm -rf $MODPATH/zygisk $MODPATH/lib
  else
    set_perm_recursive $MODPATH/zygisk 0 0 0755 0644
    set_perm_recursive $MODPATH/lib 0 0 0755 0644
    for s in post-fs-data.sh service.sh uninstall.sh; do [ -f $MODPATH/$s ] && set_perm $MODPATH/$s 0 0 0755; done
    mkdir -p /data/adb/micmask
    # 覆盖升级：保留旧模块目录里的白名单（新装默认空）
    OLD=/data/adb/modules/micmask_privapp/targets.txt
    [ -f /data/adb/micmask/targets.txt ] || { [ -f $OLD ] && cp -f $OLD /data/adb/micmask/targets.txt; }
    [ -f /data/adb/micmask/targets.txt ] && cp -f /data/adb/micmask/targets.txt $MODPATH/targets.txt
    ui_print "- 进程内供音（Zygisk）已包含：需要管理器开启 Zygisk（Magisk 的 Zygisk，或 KernelSU / APatch + Zygisk Next 等）"
    ui_print "- 重启后在 MicMask「设置 → 运行模式」里开启「进程内供音（模块）」并选择目标应用"
    ui_print "- 注意：进程内供音会把代码加载进所选应用，游戏的反作弊可能检测到，请自行斟酌"
  fi
fi

# ---- 防卡开机自救与开机诊断（post-fs-data.sh / service.sh / diag-export.sh）：(重)刷 = 回到 normal，保留历史诊断
mkdir -p /data/adb/micmask/diag
chmod 0700 /data/adb/micmask /data/adb/micmask/diag
WDN=$(sed -n 's/^watchdog_reboots=//p' /data/adb/micmask/diag/state 2>/dev/null)
WDL=$(sed -n 's/^last_watchdog_reboot=//p' /data/adb/micmask/diag/state 2>/dev/null)
RSC=$(sed -n 's/^rescues=//p' /data/adb/micmask/diag/state 2>/dev/null)
printf 'mode=normal\nfail=0\nrescues=%s\nlast=\nreason=\nwatchdog_reboots=%s\nlast_watchdog_reboot=%s\n' "${RSC:-0}" "${WDN:-0}" "${WDL:-0}" > /data/adb/micmask/diag/state
rm -f /data/adb/micmask/diag/RESCUE.txt
for s in post-fs-data.sh service.sh uninstall.sh diag-export.sh; do [ -f $MODPATH/$s ] && set_perm $MODPATH/$s 0 0 0755; done
{ echo "installed=$(date '+%F %T %z')"; echo "module=$(grep_prop version $MODPATH/module.prop) ($(grep_prop versionCode $MODPATH/module.prop))"
  echo "app=$VER"; echo "api=$API"; echo "arch=$ARCH"; echo "part=$PART"
  echo "magisk=$MAGISK_VER_CODE ksu=$KSU $KSU_VER apatch=$APATCH $APATCH_VER"
  echo "other_zygisk=$(grep -l -i zygisk /data/adb/modules/*/module.prop 2>/dev/null | grep -v micmask_privapp | tr '\n' ' ')"
  echo "privapp_enforce=$(getprop ro.control_privapp_permissions)"
  echo "fp=$(getprop ro.build.fingerprint)"
} > /data/adb/micmask/diag/install.txt 2>/dev/null
ui_print "- 防卡开机：开机没完成（持续 ≥45 秒，或系统进程反复重启）时，下次开机自动关闭本模块的系统权限与进程内供音；"
ui_print "  再失败一次则整体停用本模块。MicMask App 会提示并可逐项恢复"

ui_print "- 完成。请重启手机，然后打开 MicMask →「设置 → 运行模式」查看「系统权限模式」"
ui_print "- 若重启后没有出现，再重启一次（个别系统第二次开机才把权限给到已安装的 App）"
ui_print "- 以后 App 正常覆盖更新即可，权限会保留；卸载 App 前请先移除本模块"
