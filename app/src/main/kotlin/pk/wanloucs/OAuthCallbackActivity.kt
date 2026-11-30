package pk.wanloucs

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import pk.wanloucs.databinding.ActivityOauthCallbackBinding
import pk.wanloucs.net.AuthCallback
import pk.wanloucs.net.GitHubAuth

/**
 * GitHub OAuth 的浏览器回调入口。
 *
 * ## 它为什么必须是一个独立 Activity
 *
 * 授权码流程的最后一跳是浏览器发起的一次 `VIEW` Intent，指向自定义 scheme
 * `wanloucs://oauth/github/callback`。系统会把这次跳转交给**能处理该 scheme 的
 * 组件**，而不是交还给我们自己启动的那个 Activity。所以清单里必须有一个
 * `exported="true"` 的入口来接收它 —— 这就是本类。
 *
 * ## 一条回调用三件事做完
 *
 * 1. [GitHubAuth.takeCallback] 校验 `state`，把结果分成「有授权码 / 用户拒绝 / 不可信」；
 * 2. [GitHubAuth.exchangeToken] 用授权码 + `code_verifier` 换访问令牌；
 * 3. [GitHubAuth.verify] 确认令牌有效后落盘，然后回到设置页。
 *
 * 校验失败或用户拒绝都不会留在本页：统一弹一句原因再跳回设置页，用户不必
 * 自己按返回键从一堆空白页里绕出来。
 */
class OAuthCallbackActivity : AppCompatActivity() {

    private lateinit var b: ActivityOauthCallbackBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityOauthCallbackBinding.inflate(layoutInflater)
        setContentView(b.root)
        handleCallback(intent)
    }

    /**
     * 清单里声明了 `singleTop`：同一秒内连点两次授权时，第二次会复用本实例，
     * 必须在这里重新处理，否则第二次回调会被静默丢掉。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCallback(intent)
    }

    private fun handleCallback(intent: Intent?) {
        when (val callback = GitHubAuth.takeCallback(this, intent?.data)) {
            is AuthCallback.Code -> exchange(callback.code)
            is AuthCallback.Denied -> leave(callback.reason)
            is AuthCallback.Invalid -> leave(callback.reason)
        }
    }

    /**
     * 用授权码换令牌。
     *
     * 协程绑在 Activity 生命周期上：用户在这一步按了返回键就取消，
     * 不会有一个已经没界面的页面在后面偷偷写 SharedPreferences。
     */
    private fun exchange(code: String) {
        val clientId = GitHubAuth.clientId(this)
        if (clientId.isEmpty()) {
            GitHubAuth.clearPending(this)
            leave(getString(R.string.github_client_missing))
            return
        }

        b.tvCallbackStatus.text = getString(R.string.github_callback_exchanging)
        lifecycleScope.launch {
            try {
                val token = GitHubAuth.exchangeToken(this@OAuthCallbackActivity, clientId, code)
                val account = GitHubAuth.verify(token)
                GitHubAuth.save(this@OAuthCallbackActivity, token, account)
                leave(getString(R.string.github_login_done, account.login))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 失败时一定要把这次没走完的参数清掉：设置页的 onResume 靠
                // `hasPending` 判断要不要解除「正在等待授权…」，不清就会一直卡在那。
                GitHubAuth.clearPending(this@OAuthCallbackActivity)
                leave(getString(R.string.github_login_failed, e.message ?: "未知错误"))
            }
        }
    }

    /**
     * 收尾：弹一句结果，把设置页拉回前台，然后自己退出。
     *
     * `CLEAR_TOP | SINGLE_TOP` 是为了复用栈里那个设置页实例 —— 它的「登录 GitHub」
     * 一行正好在 `onResume` 里重画，回来就能看到 @用户名，而不是新开一页。
     */
    private fun leave(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        startActivity(
            Intent(this, SettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }
}