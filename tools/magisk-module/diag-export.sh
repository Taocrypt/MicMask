#!/system/bin/sh
# MicMask 模块：把开机诊断摘要与日志包交给 App。由 service.sh（开机完成后）或 post-fs-data.sh（整体停用那一次）调用。
# 目标：App 自己的设备加密（DE）私有目录 /data/user_de/0/com.taocrypt.micmask/files/module-diag/
#   - DE 存储在 post-fs-data 时已解密，App 不需要 root 就能读（createDeviceProtectedStorageContext().filesDir）
#   - 属主改成 App uid，SELinux 标签照抄 App 包目录本身的标签（带该 App 的 MLS 类别），不依赖 restorecon 规则
# 导出：RESCUE.txt（有自救时）、state.txt、boots.txt（最近 4 次开机的阶段时间戳与判定）、last-boots.tgz（本次 + 上一次）、
#       incident-latest.tgz（最近一次事故快照）、exported_at；总量超过 8 MB 时只留摘要。
# 完整诊断留在 /data/adb/micmask/diag（root 0700），App「导出日志」时经 su 拉取。
R=${MM_ROOT:-}
PKG=com.taocrypt.micmask
G=$R/data/adb/micmask/diag
B=$R/data/user_de/0/$PKG
[ -d "$B" ] || exit 0
AUID=$(awk -v p=$PKG '$1==p {print $2; exit}' $R/data/system/packages.list 2>/dev/null)
case "$AUID" in ''|*[!0-9]*) exit 0 ;; esac
CTX=$(ls -Zd "$B" 2>/dev/null | awk '{print $1}')

NEWF=0; [ -d $B/files ] || NEWF=1
O=$B/files/module-diag
mkdir -p $O
rm -f $O/*.tgz
cp -f $G/state $O/state.txt 2>/dev/null
if [ -f $G/RESCUE.txt ]; then cp -f $G/RESCUE.txt $O/RESCUE.txt; else rm -f $O/RESCUE.txt; fi
{ for b in cur boot.1 boot.2 boot.3; do
    [ -d $G/$b ] || continue
    echo "== $b verdict=$(cat $G/$b/verdict 2>/dev/null)"
    cat $G/$b/stages 2>/dev/null
  done; } > $O/boots.txt
( cd $G && tar -czf $O/last-boots.tgz cur boot.1 2>/dev/null )
INC=$(ls -1 $G/incident/*.tgz 2>/dev/null | sort | tail -n 1)
[ -n "$INC" ] && cp -f "$INC" $O/incident-latest.tgz
[ "$(du -sk $O 2>/dev/null | cut -f1)" -gt 8192 ] 2>/dev/null && rm -f $O/last-boots.tgz
date '+%Y-%m-%d %H:%M:%S %z' > $O/exported_at

[ $NEWF = 1 ] && { chown $AUID:$AUID $B/files; chmod 0771 $B/files; } 2>/dev/null
chown $AUID:$AUID $O $O/* 2>/dev/null
chmod 0700 $O; chmod 0600 $O/* 2>/dev/null
[ -n "$CTX" ] && { [ $NEWF = 1 ] && chcon "$CTX" $B/files; chcon "$CTX" $O $O/*; } 2>/dev/null
exit 0
