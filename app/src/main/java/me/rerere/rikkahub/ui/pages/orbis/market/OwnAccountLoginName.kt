package me.rerere.rikkahub.ui.pages.orbis.market

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.orbis.market.MarketClient
import me.rerere.rikkahub.data.orbis.market.ms

/** Account settings only. This field is never added to a public community profile. */
@Composable
internal fun OwnAccountLoginName() {
    val context = LocalContext.current.applicationContext
    val client = remember(context) { MarketClient(context) }
    var session by remember(client) { mutableStateOf(client.peekSessionUiState()) }
    val owner = session?.owner
    var login by remember(owner) { mutableStateOf(session?.savedLogin.orEmpty()) }
    var failed by remember(owner) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(client, retry) {
        val loaded = client.loadSessionUiState()
        session = loaded
        val liveOwner = loaded.owner
        if (liveOwner.isNullOrBlank()) {
            login = ""
            failed = false
            return@LaunchedEffect
        }
        if (loaded.savedLogin.isNotBlank() && login.isBlank()) {
            login = loaded.savedLogin
        }
        failed = false
        try {
            val me = client.get("/me")
            if (me.ms("id") == liveOwner && client.loadCommunityOwner() == liveOwner) {
                login = me.ms("login")
            }
            failed = login.isBlank()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = login.isBlank() }
    }
    if(login.isNotBlank()) {
        SelectionContainer { Text("登录账号名：$login") }
        Text("换手机登录或找回密码时使用这个账号名，不是昵称或社区号码。")
    } else if(failed) {
        TextButton(onClick = { retry++ }) { Text("暂未读到登录账号名，点此重试") }
    } else Text("正在读取登录账号名…")
}
