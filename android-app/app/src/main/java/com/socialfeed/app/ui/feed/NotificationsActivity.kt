package com.socialfeed.app.ui.feed

import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.socialfeed.app.databinding.ActivityNotificationsBinding
import com.socialfeed.app.databinding.ItemMemberBinding
import com.socialfeed.app.groups.GroupUi
import com.socialfeed.app.safety.Safety
import com.socialfeed.app.social.Social
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** « J'aime », commentaires et nouveaux abonnés, du plus récent au plus ancien. */
class NotificationsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityNotificationsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityNotificationsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "🔔 Notifications"
        binding.swipeRefresh.setOnRefreshListener { load() }
        binding.btnSuggestions.setOnClickListener { PostUi.suggestions(this) }
        load()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun load() {
        binding.swipeRefresh.isRefreshing = true
        lifecycleScope.launch {
            val blocked = runCatching { Safety.blocked().first().map { it.uid }.toSet() }.getOrDefault(emptySet())
            val list = runCatching { Social.notifications() }.getOrDefault(emptyList()).filter { it.actorId !in blocked }
            runCatching { Social.markSeen() }
            binding.container.removeAllViews()
            binding.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            binding.btnSuggestions.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            list.forEach { n ->
                val row = ItemMemberBinding.inflate(layoutInflater, binding.container, false)
                val name = n.actorName.ifBlank { "@${n.actorUsername}" }
                row.tvInitials.text = GroupUi.initials(name)
                row.tvInitials.background = GroupUi.circle(GroupUi.colorFor(n.actorId))
                val what = when (n.kind) {
                    "like" -> "❤️ $name a aimé votre publication"
                    "comment" -> "💬 $name a commenté : « ${n.text.take(120)} »"
                    else -> "👤 $name s'est abonné(e) à vous"
                }
                val time = n.at?.toDate()?.let {
                    DateUtils.getRelativeTimeSpanString(it.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                } ?: ""
                row.tvMemberName.text = "$what\n$time"
                row.tvMemberName.maxLines = 4
                row.root.setOnClickListener { ProfileActivity.open(this@NotificationsActivity, n.actorId) }
                binding.container.addView(row.root)
            }
            binding.swipeRefresh.isRefreshing = false
        }
    }
}
