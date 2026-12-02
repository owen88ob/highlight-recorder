package com.highlightrecorder.ui.community

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.caverock.androidsvg.SVG
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 社区账号页:登录 / 注册(图形验证码→邮箱验证码→用户名密码,流程按后端 P1 接口)。
 * 注册成功/登录成功后 onDone(回上一页)。
 */
@Composable
fun AccountScreen(
    onBack: () -> Unit,
    onDone: () -> Unit,
    onLoggedOut: () -> Unit = onBack,
    onMessages: () -> Unit = {},
) {
    val vm: CommunityViewModel = viewModel()
    val submitting by vm.submitting.collectAsState()
    val error by vm.error.collectAsState()
    val info by vm.info.collectAsState()
    val captcha by vm.captcha.collectAsState()
    val account by vm.account.collectAsState()
    val loggingOut by vm.loggingOut.collectAsState()

    var isRegister by remember { mutableStateOf(false) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var password2 by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var captchaText by remember { mutableStateOf("") }
    var emailCode by remember { mutableStateOf("") }
    var codeSent by remember { mutableStateOf(false) }

    // 切到注册即拉图形验证码
    LaunchedEffect(isRegister) { if (isRegister) vm.refreshCaptcha() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!account.hydrated) {
            Text("正在读取账号…")
            return@Column
        }
        if (account.loggedIn) {
            Text("社区账号", style = MaterialTheme.typography.headlineSmall)
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(account.username ?: "已登录", style = MaterialTheme.typography.titleMedium)
                    Text(account.email ?: "", style = MaterialTheme.typography.bodySmall)
                    Text("当前已登录,可上传高光到社区", style = MaterialTheme.typography.bodySmall)
                }
            }
            OutlinedButton(
                onClick = { vm.requestLogout(onLoggedOut) },
                enabled = !loggingOut,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("退出登录") }
            TextButton(onClick = onDone, enabled = !loggingOut, modifier = Modifier.fillMaxWidth()) { Text("我的视频") }
            OutlinedButton(onClick = onMessages, modifier = Modifier.fillMaxWidth()) { Text("站内消息") }
            OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("返回") }
            return@Column
        }

        Text(if (isRegister) "注册社区账号" else "登录社区账号", style = MaterialTheme.typography.headlineSmall)
        Text("上传高光到社区需要账号;仅浏览不用登录", style = MaterialTheme.typography.bodySmall)

        OutlinedTextField(
            value = email, onValueChange = { email = it },
            label = { Text("邮箱") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            modifier = Modifier.fillMaxWidth(),
        )

        if (isRegister) {
            // ---- 图形验证码(svg 一次性,点图刷新)----
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        value = captchaText, onValueChange = { captchaText = it },
                        label = { Text("图形验证码") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    CaptchaImage(
                        svg = captcha?.svg,
                        onRefresh = { vm.refreshCaptcha() },
                    )
                }
            }
            if (codeSent) {
                OutlinedTextField(
                    value = emailCode, onValueChange = { emailCode = it },
                    label = { Text("邮箱验证码(6 位)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = username, onValueChange = { username = it },
                    label = { Text("用户名(2–16 位中英数下划线)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        OutlinedTextField(
            value = password, onValueChange = { password = it },
            label = { Text(if (isRegister) "密码(≥8 位,含字母和数字)" else "密码") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        if (isRegister && codeSent) {
            OutlinedTextField(
                value = password2, onValueChange = { password2 = it },
                label = { Text("再输一遍密码") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        info?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }

        Button(
            onClick = {
                if (isRegister) {
                    if (!codeSent) {
                        vm.sendEmailCode(captcha?.captchaId ?: "", captchaText, email) { codeSent = true }
                    } else {
                        vm.register(email, emailCode, username, password, password2) {
                            isRegister = false
                            codeSent = false
                        }
                    }
                } else {
                    vm.login(email, password, onDone)
                }
            },
            enabled = !submitting && email.isNotBlank() && password.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (submitting) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(8.dp))
            }
            Text(
                when {
                    !isRegister -> "登录"
                    !codeSent -> "发送邮箱验证码"
                    else -> "完成注册"
                },
            )
        }

        TextButton(onClick = {
            isRegister = !isRegister
            codeSent = false
        }, modifier = Modifier.fillMaxWidth()) {
            Text(if (isRegister) "已有账号?去登录" else "没有账号?注册一个")
        }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }
}

/** 服务端 svg 验证码渲染(androidsvg → Bitmap;点击换一张) */
@Composable
private fun CaptchaImage(svg: String?, onRefresh: () -> Unit) {
    var bitmap by remember(svg) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(svg) {
        bitmap = svg?.let { text ->
            withContext(Dispatchers.Default) {
                runCatching {
                    val doc = SVG.getFromString(text)
                    val w = (doc.documentWidth.takeIf { it > 0 } ?: 120f).toInt()
                    val h = (doc.documentHeight.takeIf { it > 0 } ?: 48f).toInt()
                    val bmp = Bitmap.createBitmap(w * 2, h * 2, Bitmap.Config.ARGB_8888)
                    val picture: Picture = doc.renderToPicture()
                    Canvas(bmp).apply {
                        scale(2f, 2f)
                        drawPicture(picture)
                    }
                    bmp
                }.getOrNull()
            }
        }
    }

    if (bitmap != null) {
        Image(
            bitmap = bitmap!!.asImageBitmap(),
            contentDescription = "图形验证码,点击换一张",
            modifier = Modifier
                .height(48.dp)
                .clickable(onClick = onRefresh),
        )
    } else {
        TextButton(onClick = onRefresh) { Text("加载验证码") }
    }
}
