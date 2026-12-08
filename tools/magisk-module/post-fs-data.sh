#!/system/bin/sh
# MicMask 模块 post-fs-data（开机早期，zygote 之前）：
#   1. 开机诊断：判定「上一次开机」是否卡住，轮转保留最近 4 次开机的诊断，后台限时抓 logcat / dmesg
#   2. 防卡开机自救：上次开机没完成 → 先「软禁用」（不挂 priv-app、不加载 Zygisk loader），软禁用后再失败 → 写 disable 整体停用
#   3. 原有：建「进程内供音」共享通道 /dev/micmask（pcm / stat / targets.txt / status，新增 zyg 阶段标记）
#
# 这里是阻塞阶段（Magisk / KernelSU 上限都是 35 s）：只做本地文件操作，不等待任何东西；抓日志一律放后台并加 timeout。
# 任何一步失败都不能 exit 非 0、不能卡住。
#
# 目录（root 0700）：
#   /data/adb/micmask/diag/state        键值：mode=normal|soft|partial|hard  fail=<连续失败次数>  rescues=<累计自救次数>
#                                       last=<上次自救 epoch> reason=<原因猜测> watchdog_reboots / last_watchdog_reboot（service.sh 写）
#   /data/adb/micmask/diag/cur/         本次开机：stages（阶段时间戳）、hb（心跳）、logcat.txt*、dmesg.txt、zyg.txt（Zygisk 阶段）
#   /data/adb/micmask/diag/boot.1..3/   前 1..3 次开机（boot.1 = 上一次），含上一次的 pstore / last_kmsg 与 verdict
#   /data/adb/micmask/diag/incident/    自救时的事故快照（tgz，保留最近 3 个）
#   /data/adb/micmask/diag/RESCUE.txt   最近一次自救说明（diag-export.sh 交给 App 提示用户）
#   /data/adb/micmask/diag/norescue     存在 = 只诊断、不自救（开发调试用）
#
# 测试：MM_ROOT=<前缀> 把所有绝对路径挪到前缀下（沙箱模拟用），正式包里为空。
MODDIR=${0%/*}
R=${MM_ROOT:-}
PKG=com.taocrypt.micmask
P=$R/data/adb/micmask
G=$P/diag
D=$R/dev/micmask
PCM_SIZE=192128
STAT_SIZE=4160
CTX=u:object_r:micmask_shm:s0
LONG_BOOT=45       # 上次开机没到 boot_completed 且持续 ≥ 45 s（post-fs-data 起算到最后一次心跳，uptime）→ 算一次失败
LOOP_RESTARTS=2    # 或：没完成且期间 system_server / zygote 重启（pid 变化）≥ 2 次 → 也算失败（不论时长）
LOGCAT_SECS=240    # 后台抓 logcat / dmesg 的时长上限

now() { date +%s; }
up() { cut -d' ' -f1 $R/proc/uptime 2>/dev/null | cut -d. -f1; }
mark() { echo "$(now) $(up) $*" >> $G/cur/stages 2>/dev/null; }
kv() { sed -n "s/^$1=//p" $G/state 2>/dev/null | head -n 1; }
num() { case "$1" in ''|*[!0-9]*) echo 0 ;; *) echo "$1" ;; esac; }
save_state() {
  { echo "mode=$MODE"; echo "fail=$FAIL"; echo "rescues=$RESC"; echo "last=$LAST"; echo "reason=$REASON"
    echo "watchdog_reboots=$WDN"; echo "last_watchdog_reboot=$WDL"; } > $G/state.tmp && mv -f $G/state.tmp $G/state
}

mkdir -p $G/incident
chmod 0700 $P $G 2>/dev/null

MODE=$(kv mode); [ -n "$MODE" ] || MODE=normal
FAIL=$(num "$(kv fail)")
RESC=$(num "$(kv rescues)")
LAST=$(kv last)
REASON=$(kv reason)
WDN=$(num "$(kv watchdog_reboots)")
WDL=$(num "$(kv last_watchdog_reboot)")
# 上次是 hard（写了 disable），现在脚本又在跑 = 用户在管理器里手动重新启用了：回到 soft（skip_mount / zygisk.off 还在），
# 由 App 里的恢复按钮逐项恢复；想一次全恢复也可以重刷模块（customize.sh 会重置为 normal）
[ "$MODE" = hard ] && MODE=soft

# ---------------------------------------------------------------- 1. 判定上一次开机（cur 还是上一次的）
PREV=none
if [ -f $G/cur/stages ]; then
  if grep -q ' boot_completed' $G/cur/stages; then
    PREV=ok
  else
    first=$(awk '$3=="pfs_begin"{print $2; exit}' $G/cur/stages)
    last=$(cut -d' ' -f2 $G/cur/hb 2>/dev/null)
    [ -n "$last" ] || last=$(tail -n 1 $G/cur/stages | cut -d' ' -f2)
    first=$(num "$first"); last=$(num "$last")
    ssn=$(grep -c ' ss_restart ' $G/cur/stages)
    zyn=$(grep -c ' zy_restart ' $G/cur/stages)
    if [ $((last - first)) -ge $LONG_BOOT ] || grep -q ' watchdog_reboot' $G/cur/stages \
       || [ "$ssn" -ge $LOOP_RESTARTS ] || [ "$zyn" -ge $LOOP_RESTARTS ]; then PREV=fail; else PREV=short; fi
    PREV_DUR=$((last - first))
  fi
fi

# ---------------------------------------------------------------- 2. 轮转（cur → boot.1 → boot.2 → boot.3，连同本次共保留 4 次）
rm -rf $G/boot.3
[ -d $G/boot.2 ] && mv -f $G/boot.2 $G/boot.3
[ -d $G/boot.1 ] && mv -f $G/boot.1 $G/boot.2
[ -d $G/cur ] && mv -f $G/cur $G/boot.1
mkdir -p $G/cur
mark pfs_begin prev=$PREV prev_dur=${PREV_DUR:-} mode=$MODE fail=$FAIL module=$(sed -n 's/^versionCode=//p' $MODDIR/module.prop)
# 上一次开机的内核日志（pstore / last_kmsg 描述的是「上一次」，所以放进 boot.1）
if [ -d $G/boot.1 ]; then
  for f in $R/sys/fs/pstore/console-ramoops* $R/sys/fs/pstore/dmesg-ramoops* $R/proc/last_kmsg; do
    [ -r "$f" ] && tail -c 262144 "$f" > "$G/boot.1/$(basename "$f").txt" 2>/dev/null
  done
  echo "$PREV" > $G/boot.1/verdict
fi

case $PREV in
  ok|none) FAIL=0 ;;
  fail) FAIL=$((FAIL + 1)) ;;
  short) : ;;   # 10 来秒就被强制重启：多半是用户自己按的，不加也不清
esac

# ---------------------------------------------------------------- 3. 自动降级
classify() { # 从失败那次开机的日志猜原因（只写进 RESCUE.txt 给 App / 反馈看，不影响降级动作）
  L=$G/boot.1
  if cat $L/logcat.txt* 2>/dev/null | grep -q 'privapp-permissions allowlist'; then echo privapp-allowlist
  elif cat $L/logcat.txt* $L/zyg.txt 2>/dev/null | grep -q -E 'libmicmask_zyg|MicMaskZyg.*(FATAL|abort)'; then echo micmask-zygisk
  elif cat $L/logcat.txt* 2>/dev/null | grep -q -i -E 'zygisk.*(fatal|abort|crash)'; then echo zygisk-env
  elif cat $L/logcat.txt* 2>/dev/null | grep -q -E 'FATAL EXCEPTION IN SYSTEM PROCESS'; then echo system_server-crash
  elif grep -q ' watchdog_reboot' $L/stages 2>/dev/null; then echo watchdog-loop
  else echo unknown; fi
}
snapshot() { # 事故快照：失败那次开机的诊断 + 当时的 state，保留最近 3 个
  ts=$(date +%Y%m%d-%H%M%S)
  tar -czf $G/incident/$ts.tgz -C $G boot.1 state 2>/dev/null
  set -- $(ls -1 $G/incident/*.tgz 2>/dev/null | sort)
  while [ $# -gt 3 ]; do rm -f "$1"; shift; done
  echo $ts
}
write_rescue() { # $1=动作
  { echo "time=$(date '+%Y-%m-%d %H:%M:%S %z')"; echo "epoch=$(now)"; echo "mode=$MODE"; echo "action=$1"; echo "reason=$REASON"
    echo "incident=$INC"; echo "manager=$MGR"; echo "prev_dur=${PREV_DUR:-}"; } > $G/RESCUE.txt
}
MGR=magisk; [ "$KSU" = true ] && MGR=kernelsu; [ "$APATCH" = true ] && MGR=apatch
apply_soft() {
  touch $MODDIR/skip_mount                                           # system/（priv-app + privapp XML + hiddenapi XML）不挂
  [ -d $MODDIR/zygisk ] && mv -f $MODDIR/zygisk $MODDIR/zygisk.off   # Zygisk loader 不加载（不进任何应用、不供音）
  MODE=soft; FAIL=0; RESC=$((RESC + 1)); LAST=$(now)
}
apply_hard() {
  touch $MODDIR/disable                                              # 整个模块停用：脚本、sepolicy、挂载都不再执行
  MODE=hard; FAIL=0; RESC=$((RESC + 1)); LAST=$(now)
}

if [ ! -f $G/norescue ] && [ $FAIL -ge 1 ]; then
  REASON=$(classify)
  INC=$(snapshot)
  if [ "$MODE" = normal ] || [ "$MODE" = partial ]; then
    apply_soft; save_state; write_rescue soft
    mark rescue soft reason=$REASON
    # Magisk：模块 post-fs-data 脚本跑完后会重新收集模块再挂载 / 加载 Zygisk，所以 skip_mount 与 zygisk.off 本次开机就生效，
    #         赶在 Magisk 自己「连续 2 次没开完机 → 第 3 次开机停用全部模块并关 Zygisk」之前。
    # KernelSU / APatch：挂载在模块脚本之后，skip_mount 预计本次生效；Zygisk Next 等何时读模块列表未核实，最迟下次开机。
  else
    apply_hard; save_state; write_rescue hard
    mark rescue hard reason=$REASON
    # 停用后 service.sh 不会再跑：现在就把说明交给 App（DE 存储在 post-fs-data 时已可用）
    [ -f $MODDIR/diag-export.sh ] && sh $MODDIR/diag-export.sh >/dev/null 2>&1
    exit 0
  fi
else
  save_state
fi

# ---------------------------------------------------------------- 4. 后台抓日志（不阻塞；各自 timeout，有大小上限）
if [ -z "$R" ]; then
  ( timeout $LOGCAT_SECS /system/bin/logcat -b main,system,crash,events -v threadtime -f $G/cur/logcat.txt -r 1024 -n 3 \
      '*:W' PackageManager:I PackageManagerService:I PackageSettings:I SystemConfig:I PermissionManager:I \
      Zygote:I zygote:I zygote64:I SystemServer:I SystemServerTiming:I ActivityManager:I RescueParty:V \
      Watchdog:V auditd:V MicMaskZyg:V Magisk:V KernelSU:V ) </dev/null >/dev/null 2>&1 &
  ( timeout $LOGCAT_SECS /system/bin/dmesg -w 2>/dev/null | head -c 2097152 > $G/cur/dmesg.txt ) </dev/null >/dev/null 2>&1 &
fi

# ---------------------------------------------------------------- 5. 原有：/dev/micmask 共享通道
AUID=$(awk -v p=$PKG '$1==p {print $2; exit}' $R/data/system/packages.list 2>/dev/null)
case "$AUID" in ''|*[!0-9]*) AUID=0 ;; esac
mk() { # 文件 大小：已存在且大小对就保留，否则重建为全 0
  if [ ! -f "$1" ] || [ "$(stat -c %s "$1" 2>/dev/null)" != "$2" ]; then
    rm -f "$1"
    dd if=/dev/zero of="$1" bs="$2" count=1 2>/dev/null || truncate -s "$2" "$1"
  fi
}
mkdir -p $D
mk $D/pcm $PCM_SIZE
mk $D/stat $STAT_SIZE
: > $D/zyg                                    # Zygisk 阶段标记（loader 追加写，service.sh 收进 cur/zyg.txt）
if [ ! -f $D/targets.txt ]; then
  if [ -f $P/targets.txt ]; then cp -f $P/targets.txt $D/targets.txt
  elif [ -f $MODDIR/targets.txt ]; then cp -f $MODDIR/targets.txt $D/targets.txt
  else : > $D/targets.txt; fi
fi
MV=$(sed -n 's/^version=//p' $MODDIR/module.prop)
MC=$(sed -n 's/^versionCode=//p' $MODDIR/module.prop)
{ echo "module=$MV"; echo "module_code=$MC"; echo "app_uid=$AUID"; echo "pcm=$PCM_SIZE"; echo "stat=$STAT_SIZE"; echo "boot=$(now)"
  echo "mode=$MODE"; [ "$MODE" != normal ] && echo "rescue=$(sed -n 's/^time=//p' $G/RESCUE.txt 2>/dev/null)"; } > $D/status
chown 0:0 $D; chmod 0755 $D
chown $AUID:2000 $D/pcm $D/targets.txt $D/status; chmod 0664 $D/pcm $D/targets.txt $D/status
chown $AUID:2000 $D/stat $D/zyg; chmod 0666 $D/stat $D/zyg
chcon $CTX $D $D/pcm $D/stat $D/zyg $D/targets.txt $D/status 2>/dev/null || echo "selinux=fail" >> $D/status
mark pfs_end
exit 0
