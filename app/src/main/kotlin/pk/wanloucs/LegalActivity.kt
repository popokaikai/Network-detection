package pk.wanloucs

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.wanloucs.databinding.ActivityLegalBinding

/**
 * 条款页（二级子页）：隐私政策 / 用户协议共用一套布局。
 *
 * 正文存放在 assets/legal/ 目录下的 md 文件，运行时按 [EXTRA_TYPE] 读取，
 * 这样条款改版只改 assets 文本，不必碰资源表，也不必重新组织布局。
 */
class LegalActivity : BaseActivity() {

    private lateinit var b: ActivityLegalBinding
    private var type: String = TYPE_PRIVACY

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityLegalBinding.inflate(layoutInflater)
        setContentView(b.root)

        // 二级页不做入场动画（全应用取消切页动画），直接显示完整内容。

        type = intent.getStringExtra(EXTRA_TYPE) ?: TYPE_PRIVACY

        b.toolbar.title = titleFor(type)
        b.toolbar.setNavigationOnClickListener { finish() }

        loadTerms()
    }

    private fun titleFor(t: String): String = when (t) {
        TYPE_TERMS -> getString(R.string.terms_title)
        else -> getString(R.string.privacy_title)
    }

    /**
     * 读 assets 是阻塞 IO，放到 IO 线程；读不到（打包遗漏 / 文件名不符）时给出兜底文案，
     * 至少把联系邮箱留在页面上，用户仍然能找到人。
     */
    private fun loadTerms() {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    assets.open("legal/$type.md").bufferedReader().use { it.readText() }
                }.getOrNull()
            }
            b.tvBody.text = text?.takeIf { it.isNotBlank() }
                ?: getString(R.string.legal_load_failed, SettingsActivity.DEV_EMAIL)
        }
    }

    companion object {
        const val EXTRA_TYPE = "extra_type"
        const val TYPE_PRIVACY = "privacy"
        const val TYPE_TERMS = "terms"
    }
}