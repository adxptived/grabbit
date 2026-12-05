package com.ytloader.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import android.widget.ImageView
import coil.load
import coil.transform.CircleCropTransformation
import com.ytloader.app.SubscriptionPreviewCache
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.ytloader.app.R
import com.ytloader.app.SubscriptionsRepo
import com.ytloader.app.data.SubscriptionEntity
import com.ytloader.app.databinding.SheetSubscriptionsBinding
import com.ytloader.app.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Лист управления подписками на каналы и плейлисты с проверкой архива (Фаза 6 P2). */
class SubscriptionsSheet : BottomSheetDialogFragment() {

    private var _b: SheetSubscriptionsBinding? = null
    private val b get() = _b!!
    private val previewCache get() = SubscriptionPreviewCache(requireContext().applicationContext)
    private var reloadJob: kotlinx.coroutines.Job? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _b = SheetSubscriptionsBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        b.subAddBtn.setOnClickListener { addFromInput() }
        reload()
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }

    private fun reload() {
        reloadJob?.cancel()
        reloadJob = viewLifecycleOwner.lifecycleScope.launch {
            val list = storage { SubscriptionsRepo.list() } ?: return@launch
            if (_b == null) return@launch
            b.subsEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            b.subsList.removeAllViews()
            val cards = list.map { s -> s to buildSubCard(s).also { b.subsList.addView(it.root) } }
            val cache = previewCache
            val cached = withContext(Dispatchers.IO) { cards.map { (sub, _) -> cache.read(sub.url) } }
            cards.zip(cached).forEach { (entry, preview) ->
                val (sub, card) = entry
                bindPreview(sub, card, preview)
            }
            cards.zip(cached).forEach { (entry, preview) ->
                if (preview.avatar != null) return@forEach
                val (sub, card) = entry
                val fetched = withContext(Dispatchers.IO) {
                    try {
                        cache.fill(sub.url)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        com.ytloader.app.AppLog.w("Subscriptions", "Avatar cache: ${e.message}")
                        preview
                    }
                }
                bindPreview(sub, card, fetched)
            }
        }
    }

    private fun bindPreview(sub: SubscriptionEntity, card: Card, preview: com.ytloader.app.SubscriptionPreviewCache.Preview) {
        card.title.text = preview.title ?: sub.title
        card.avatar.load(preview.avatar ?: sub.url) {
            fallback(R.drawable.thumb_subs)
            error(R.drawable.thumb_subs)
            transformations(CircleCropTransformation())
        }
    }

    private fun subscriptionPreviewUrl(url: String): String = com.ytloader.app.SubscriptionsRepo.feedUrl(url)

    private fun addFromInput() {
        val raw = b.subUrlInput.text?.toString()?.trim().orEmpty()
        if (!SubscriptionsRepo.validUrl(raw)) {
            b.subUrlLayout.error = str(R.string.subs_add_hint)
            return
        }
        b.subUrlLayout.error = null
        b.subAddBtn.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            val saved = try {
                storage { SubscriptionsRepo.addOrUpdate(raw, raw, "web", autoDownload = false) }
            } finally {
                _b?.subAddBtn?.isEnabled = true
            }
            if (_b == null || saved == null) return@launch
            b.subUrlInput.setText("")
            Toast.makeText(requireContext(), str(R.string.subs_saved), Toast.LENGTH_SHORT).show()
            reload()
        }
    }

    private data class Card(val root: View, val title: TextView, val avatar: ImageView)

    private fun buildSubCard(sub: SubscriptionEntity): Card {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        val card = MaterialCardView(ctx).apply {
            radius = 18 * d
            cardElevation = 0f
            strokeWidth = (1 * d).toInt()
            strokeColor = ContextCompat.getColor(ctx, R.color.glass_stroke)
            setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.pill_off_card))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = (8 * d).toInt() }
        }
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (14 * d).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val avatar = ImageView(ctx).apply {
            setImageResource(R.drawable.thumb_subs)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        val title = TextView(ctx).apply {
            text = sub.title
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        body.addView(LinearLayout(ctx).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            val size = (44 * d).toInt()
            addView(avatar, LinearLayout.LayoutParams(size, size).apply { marginEnd = (12 * d).toInt() })
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })
        body.addView(TextView(ctx).apply {
            text = sub.url.takeUnless { it == sub.title } ?: ""
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            textSize = 12f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        sub.lastError?.takeIf { it.isNotBlank() }?.let { error ->
            body.addView(TextView(ctx).apply {
                text = error
                setTextColor(com.google.android.material.color.MaterialColors.getColor(this, com.google.android.material.R.attr.colorError))
            })
        }
        body.addView(buildControlsRow(sub, d))
        card.addView(body)
        return Card(card, title, avatar)
    }

    private fun buildControlsRow(sub: SubscriptionEntity, d: Float): LinearLayout {
        val ctx = requireContext()
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (8 * d).toInt() }
            addView(settingSwitch(str(R.string.subs_enabled), sub.enabled) { SubscriptionsRepo.toggleEnabled(sub.id, it) })
            addView(settingSwitch(str(R.string.subs_auto_dl), sub.autoDownload) { SubscriptionsRepo.toggleAutoDownload(sub.id, it) })
            addView(MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = str(R.string.subs_check_interval, sub.intervalHours)
                setOnClickListener {
                    val options = intArrayOf(1, 3, 6, 12, 24)
                    val labels = options.map { str(R.string.subs_check_interval, it) }.toTypedArray()
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
                        .setTitle(R.string.subs_interval_title)
                        .setSingleChoiceItems(labels, options.indexOf(sub.intervalHours)) { dialog, which ->
                            dialog.dismiss()
                            viewLifecycleOwner.lifecycleScope.launch {
                                storage { checkNotNull(com.ytloader.app.DownloadRepo.database()).subscriptions().setInterval(sub.id, options[which]) }
                                reload()
                            }
                        }.setNegativeButton(R.string.dl_otmena, null).show()
                }
            })
            addView(LinearLayout(ctx).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(
                    MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        text = str(R.string.subs_check_now)
                        setOnClickListener { btn ->
                            btn.isEnabled = false
                            viewLifecycleOwner.lifecycleScope.launch {
                                val res = try {
                                    SubscriptionsRepo.checkNow(ctx.applicationContext, sub)
                                } finally {
                                    btn.isEnabled = true
                                }
                                val msg = when {
                                    res.error != null -> res.error
                                    res.addedCount > 0 ->
                                        resources.getQuantityString(R.plurals.subs_checked_added, res.addedCount, res.addedCount)
                                    res.foundCount > 0 -> str(R.string.subs_checked_found, res.foundCount)
                                    else -> str(R.string.subs_checked_none)
                                }
                                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                                reload()
                            }
                        }
                    },
                )
                addView(
                    MaterialButton(ctx, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
                        setIconResource(R.drawable.ic_delete)
                        contentDescription = str(R.string.dl_udalit)
                        setOnClickListener {
                            viewLifecycleOwner.lifecycleScope.launch {
                                storage { SubscriptionsRepo.delete(sub.id) }
                                reload()
                            }
                        }
                    },
                )
            })
        }
    }

    private fun settingSwitch(label: String, checked: Boolean, save: (Boolean) -> Unit) =
        MaterialSwitch(requireContext()).apply {
            text = label
            isChecked = checked
            setOnCheckedChangeListener { _, value ->
                isEnabled = false
                viewLifecycleOwner.lifecycleScope.launch {
                    storage { save(value) }
                    reload()
                }
            }
        }

    private suspend fun <T> storage(action: () -> T): T? = try {
        withContext(Dispatchers.IO) { action() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        com.ytloader.app.AppLog.w("Subscriptions", "Database operation failed: ${e.message}")
        Toast.makeText(requireContext(), str(R.string.subs_error_save), Toast.LENGTH_SHORT).show()
        null
    }
}
