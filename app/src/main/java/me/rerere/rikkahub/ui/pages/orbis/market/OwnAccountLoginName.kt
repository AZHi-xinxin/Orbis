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
    val context = LocalContext.current
    val client = remember(context) { MarketClient(context) }
    val owner = client.communityOwner()
    var login by remember(owner) { mutableStateOf("") }
    var failed by remember(owner) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(owner, retry) {
        login = ""; failed = false
        if(owner.isNullOrBlank()) return@LaunchedEffect
        try {
            val me = client.get("/me")
            if(me.ms("id") == owner && client.communityOwner() == owner) login = me.ms("login")
            failed = login.isBlank()
        } catch(e: CancellationException) { throw e }
        catch(_: Exception) { failed = true }
    }
    if(login.isNotBlank()) {
        SelectionContainer { Text("登录账号名：$login") }
        Text("换手机登录或找回密码时使用这个账号名，不是昵称或社区号码。")
    } else if(failed) {
        TextButton(onClick = { retry++ }) { Text("暂未读到登录账号名，点此重试") }
    } else Text("正在读取登录账号名…")
}
