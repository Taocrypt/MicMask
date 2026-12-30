package com.taocrypt.micmask.ui2

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.VocalSepNpuDiag
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 「NPU 分离精度诊断」弹窗（入口在文件变声页「分离用 NPU」开关下，只在本机 NPU 分离校验没通过后出现，见 [VocalSepNpuDiag.available]）。
 * test9：只有一个模式（原生 / as-mask / as / tanh，各写法整图编译运行，约 3–5 分钟）；骁龙可勾选「mask 头 GELU 留 CPU」对照。
 * 没在跑：说明 + 开始诊断 + 取消；在跑：进度 +「停止诊断」+「后台运行」（关弹窗，诊断继续）；跑完：结果摘要 +「知道了」。
 * 弹窗开着、诊断在跑时保持屏幕常亮（熄屏后系统可能把 App 放到后台限速）。
 */
@Composable
internal fun VocalSepNpuDiagDialog(vm: MainViewModel, busy: Boolean, forced: Boolean = false, onDismiss: () -> Unit) {
    val prog by VocalSepNpuDiag.progress.collectAsState()
    val sum by VocalSepNpuDiag.summary.collectAsState()
    val view = LocalView.current
    var maskCpu by remember { mutableStateOf(false) }
    val mtk = remember { com.taocrypt.micmask.VocalSepNpu.mtk() }
    DisposableEffect(prog != null) {
        val on = prog != null
        if (on) view.keepScreenOn = true
        onDispose { if (on) view.keepScreenOn = false }
    }
    WindowDialog(show = true, title = tr("NPU 分离精度诊断"), onDismissRequest = onDismiss) {
        val p = prog
        val s = sum
        when {
            p != null -> {
                Text(p, fontSize = 14.sp)
                Text(tr("诊断进行中，请让 App 留在前台、屏幕保持打开。每一步的结果都会写进日志。"), fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                TextButton(tr("停止诊断"), onClick = { vm.sepNpuDiagCancel() }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
                TextButton(tr("后台运行"), onClick = onDismiss, modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    colors = ButtonDefaults.textButtonColorsPrimary())
            }
            s != null -> {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) { Text(s, fontSize = 13.sp) }
                TextButton(tr("再诊断一次"), onClick = { VocalSepNpuDiag.summary.value = null }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
                TextButton(tr("知道了"), onClick = onDismiss, modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    colors = ButtonDefaults.textButtonColorsPrimary())
            }
            else -> {
                Text(if (forced) tr("测试入口（长按「分离用 NPU」打开）：这台手机的校验已经通过，诊断只是比较几种写法的精度和速度，不影响正常使用，也不改变校验结论。")
                    else tr("这台手机上「分离用 NPU」的校验没通过，现在用 CPU 分离。诊断给开发者定位原因用，不影响正常使用，也不改变校验结论。"), fontSize = 14.sp)
                Text(if (mtk) tr("把模型里的 GELU 换成几种写法（原生、只改掩码部分、全部改写、tanh 近似）各编译运行一次；默认写法再试 NPU 不回 CPU、CPU、GPU，比较精度和速度。")
                    else tr("把模型里的 GELU 换成几种写法（原生、只改掩码部分、全部改写、tanh 近似）各编译运行一次，再试四种编译时加图配置的写法（五次多项式 + 高精度 Sigmoid、只改掩码部分的五次多项式 + 高精度 Sigmoid、只改掩码部分 + 高精度 Sigmoid、原生 + 关激活融合），比较精度和速度。"),
                    fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                if (!mtk) Text((if (maskCpu) "☑ " else "☐ ") + tr("加上对照：掩码部分的 GELU 留在 CPU（多约 2 分钟）"), fontSize = 13.sp,
                    modifier = Modifier.padding(top = 6.dp).clickable { maskCpu = !maskCpu }.padding(vertical = 6.dp))
                Text(tr("预计 {0}。期间请让 App 留在前台、屏幕保持打开，不能转换；可以随时停止，已完成的部分照样写进日志。编译的临时文件跑完会删除，跑完后请在日志页导出日志发给开发者。",
                    VocalSepNpuDiag.estimate(maskCpu && !mtk)), fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                if (busy) Text(tr("正在转换，等转换结束后再诊断。"), fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                TextButton(tr("开始诊断"), onClick = { vm.sepNpuDiagStart(maskCpu && !mtk) }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp), colors = ButtonDefaults.textButtonColorsPrimary())
                TextButton(tr("取消"), onClick = onDismiss, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        }
    }
}
