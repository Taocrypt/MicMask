#!/system/bin/sh
# MicMask 模块 service（late_start，管理器不等它结束；所有循环都在后台子 shell 里，本脚本立即返回）：
#   1. 开机看门狗：开机完成前 system_server 或 zygote 重启 ≥ 3 次 → 主动重启手机（1 小时内最多 2 次），
#      下次开机由 post-fs-data.sh 判为失败并自动降级（降级动作只在 post-fs-data 里做，两处逻辑不会不一致）
#   2. 阶段时间戳 + 心跳（post-fs-data 据此判断上一次开机卡没卡）；收走 Zygisk 阶段标记 /dev/micmask/zyg
#   3. 开机完成 + 稳定 120 s 后把诊断交给 App（diag-export.sh）
#   4. 原有：白名单从 /dev/micmask 同步到 /data/adb/micmask（重启后还原）与模块目录（loader 的回退副本）
MODDIR=${0%/*}
R=${MM_ROOT:-}
PKG=com.taocrypt.micmask
P=$R/data/adb/micmask
G=$P/diag
D=$R/dev/micmask
WATCH_MAX=600       # 看门狗最多盯 600 s；之后只标记 watchdog_timeout，不主动重启（可能只是首次开机 dexopt 慢）
RESTART_LIMIT=3     # 开机完成前 system_server 或 zygote 重启（pid 变化，不含第一次出现）≥ 3 次 → 判定软循环
MAX_RESCUE_REBOOT=2 # 看门狗 1 小时内最多主动重启 2 次，防止自救本身变成循环
POLL=${MM_POLL:-3}

now() { date +%s; }
up() { cut -d' ' -f1 $R/proc/uptime 2>/dev/null | cut -d. -f1; }
mark() { echo "$(now) $(up) $*" >> $G/cur/stages 2>/dev/null; }
kv() { sed -n "s/^$1=//p" $G/state 2>/dev/null | head -n 1; }
num() { case "$1" in ''|*[!0-9]*) echo 0 ;; *) echo "$1" ;; esac; }
setkv() { # setkv key value：改 state 里的一行
  if grep -q "^$1=" $G/state 2>/dev/null; then sed -i "s|^$1=.*|$1=$2|" $G/state; else echo "$1=$2" >> $G/state; fi
}
gp() { if [ -n "$R" ]; then cat "$R/prop/$1" 2>/dev/null; else getprop "$1" 2>/dev/null; fi; }
pid_of() { if [ -n "$R" ]; then cat "$R/pid/$1" 2>/dev/null; else pidof "$1" 2>/dev/null; fi; }
do_reboot() { if [ -n "$R" ]; then echo reboot > $R/REBOOTED; else /system/bin/reboot 2>/dev/null || setprop sys.powerctl reboot,micmask-rescue; fi; }

mkdir -p $P $G/cur
mark svc_begin

# ---------------------------------------------------------------- 1. 开机看门狗 + 心跳（后台）
(
  zy=; ss=; zyn=0; ssn=0; t0=$(up)
  while [ "$(gp sys.boot_completed)" != 1 ]; do
    z=$(pid_of zygote64); [ -n "$z" ] || z=$(pid_of zygote); z=${z%% *}
    s=$(pid_of system_server); s=${s%% *}
    if [ -n "$z" ] && [ "$z" != "$zy" ]; then
      if [ -n "$zy" ]; then zyn=$((zyn + 1)); mark zy_restart $z n=$zyn; else mark zy_first $z; fi; zy=$z
    fi
    if [ -n "$s" ] && [ "$s" != "$ss" ]; then
      if [ -n "$ss" ]; then ssn=$((ssn + 1)); mark ss_restart $s n=$ssn; else mark ss_first $s; fi; ss=$s
    fi
    echo "$(now) $(up)" > $G/cur/hb
    # Zygisk 阶段标记（loader 写在 /dev/micmask/zyg）随时收走，崩了也留得下
    [ -s $D/zyg ] && cp -f $D/zyg $G/cur/zyg.txt 2>/dev/null
    el=$(( $(up) - t0 ))
    if [ $ssn -ge $RESTART_LIMIT ] || [ $zyn -ge $RESTART_LIMIT ]; then
      mark watchdog_loop ss=$ssn zy=$zyn el=$el
      MODE=$(kv mode)
      LASTR=$(num "$(kv last_watchdog_reboot)")
      NR=$(num "$(kv watchdog_reboots)")
      [ $(( $(now) - LASTR )) -gt 3600 ] && NR=0
      if [ ! -f $G/norescue ] && [ "$MODE" != hard ] && [ $NR -lt $MAX_RESCUE_REBOOT ]; then
        # 本次开机已不可能完成：记下标记后立刻重启，下次 post-fs-data 看到 watchdog_reboot 就判为失败并降级
        setkv watchdog_reboots $((NR + 1)); setkv last_watchdog_reboot $(now)
        mark watchdog_reboot n=$((NR + 1))
        sync; sleep 1; sync
        do_reboot
        exit 0
      fi
      mark watchdog_reboot_skipped n=$NR mode=$MODE
      break
    fi
    [ $el -ge $WATCH_MAX ] && { mark watchdog_timeout el=$el; break; }
    sleep $POLL
  done

  # 等到 boot_completed（看门狗 break 后仍可能稍后完成），期间继续写心跳
  until [ "$(gp sys.boot_completed)" = 1 ]; do echo "$(now) $(up)" > $G/cur/hb; sleep 5; done
  mark boot_completed boot_reason=$(gp sys.boot.reason)
  setkv fail 0
  # 再活 120 s 才算「稳定」（开机后 SystemUI 等崩溃循环由 RescueParty 处理；这里只记，不自救）
  [ -n "$R" ] || sleep 120
  mark stable
  [ -s $D/zyg ] && cp -f $D/zyg $G/cur/zyg.txt 2>/dev/null
  # 用户解锁后把诊断交给 App（DE 存储不需要解锁，等一下是为了让 App 目录与 packages.list 都已就绪）
  i=0; while [ -z "$R" ] && [ "$(gp sys.user.0.ce_available)" != true ] && [ $i -lt 120 ]; do sleep 5; i=$((i + 1)); done
  [ -f $MODDIR/diag-export.sh ] && sh $MODDIR/diag-export.sh >/dev/null 2>&1
) </dev/null >/dev/null 2>&1 &
[ -n "$MM_SYNC" ] && wait

# ---------------------------------------------------------------- 2. 原有：白名单同步（软禁用时也照跑，App 改的白名单不丢）
if [ -z "$R" ]; then
  (
    while true; do
      if [ -f $D/targets.txt ] && ! cmp -s $D/targets.txt $P/targets.txt 2>/dev/null; then
        cp -f $D/targets.txt $P/targets.txt.tmp && mv -f $P/targets.txt.tmp $P/targets.txt
        cp -f $D/targets.txt $MODDIR/targets.txt
        chmod 0644 $MODDIR/targets.txt
      fi
      sleep 3
    done
  ) </dev/null >/dev/null 2>&1 &
fi
exit 0
