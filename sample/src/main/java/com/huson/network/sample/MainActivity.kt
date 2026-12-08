package com.huson.network.sample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { SampleScreen() }
            }
        }
    }
}

@Composable
private fun SampleScreen(vm: SampleViewModel = viewModel()) {
    val states by vm.states.collectAsState()
    val token by Session.tokenFlow.collectAsState()
    val reLoginMessage by AuthEvents.reLogin.collectAsState()
    val upload by vm.upload.collectAsState()
    val download by vm.download.collectAsState()

    // 收到重新登录事件后弹框。真实项目里一般放在 Application 或基类 Activity 里统一处理
    reLoginMessage?.let { message ->
        AlertDialog(
            onDismissRequest = vm::dismissReLogin,
            title = { Text("温馨提示") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = vm::login) { Text("重新登录") } },
            dismissButton = { TextButton(onClick = vm::dismissReLogin) { Text("取消") } },
        )
    }

    LazyColumn(
        modifier = Modifier.safeDrawingPadding().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("KotlinNetWork 示例", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 16.dp))
            Text(
                "当前 token：${token ?: "未登录"}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            TransferCard("上传文件", "NetClient.upload<T>() → Flow<TransferState<T>>", upload) {
                Button(onClick = vm::startUpload, enabled = !upload.running) { Text("上传") }
            }
        }
        item {
            TransferCard("下载文件（断点续传）", "NetClient.download() → Flow<TransferState<File>>", download) {
                Button(onClick = vm::startDownload, enabled = !download.running) { Text("开始") }
                OutlinedButton(onClick = vm::pauseDownload, enabled = download.running) { Text("暂停") }
                OutlinedButton(onClick = vm::deleteDownload) { Text("删除") }
            }
        }
        items(vm.demos, key = { it.title }) { demo ->
            DemoCard(demo, states[demo.title] ?: ViewState.Idle, onRun = { vm.run(demo) })
        }
    }
}

@Composable
private fun TransferCard(
    title: String,
    api: String,
    ui: TransferUi,
    actions: @Composable () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(api, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LinearProgressIndicator(progress = { ui.percent / 100f }, modifier = Modifier.fillMaxWidth())
            Text(ui.text, style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
        }
    }
}

@Composable
private fun DemoCard(demo: Demo, state: ViewState<Any?>, onRun: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(demo.title, style = MaterialTheme.typography.titleMedium)
                    Text(demo.api, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(8.dp))
                Button(onClick = onRun, enabled = state != ViewState.Loading) { Text("请求") }
            }
            Text(
                text = state.describe(),
                style = MaterialTheme.typography.bodyMedium,
                color = state.color(),
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

private fun ViewState<Any?>.describe(): String = when (this) {
    ViewState.Idle -> "点击“请求”发起调用"
    ViewState.Loading -> "请求中…"
    is ViewState.Success -> "Success：${if (data == Unit) "（无数据）" else data}\nreturnInfo：$message"
    is ViewState.Empty -> "Empty：$message"
    is ViewState.Fail -> "Fail：code=$errorCode，$errorMsg"
    is ViewState.Error -> "Error：${exception.javaClass.name.substringAfterLast('.').replace('$', '.')}，${exception.message}"
}

@Composable
private fun ViewState<Any?>.color(): Color = when (this) {
    is ViewState.Success -> MaterialTheme.colorScheme.primary
    is ViewState.Fail, is ViewState.Error -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
