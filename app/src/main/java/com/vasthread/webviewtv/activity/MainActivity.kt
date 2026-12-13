package com.vasthread.webviewtv.activity

import android.annotation.SuppressLint
import android.os.Bundle
import android.util.Log
import org.json.JSONArray
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.vasthread.webviewtv.R
import com.vasthread.webviewtv.misc.WebKernel
import com.vasthread.webviewtv.misc.preference
import com.vasthread.webviewtv.playlist.Channels
import com.vasthread.webviewtv.playlist.Channels.Channel
import com.vasthread.webviewtv.update.UpdateManager
import com.vasthread.webviewtv.widget.ChannelPlayerView
import com.vasthread.webviewtv.widget.ChannelSheetView
import com.vasthread.webviewtv.widget.QualitySheetView
import com.vasthread.webviewtv.widget.SettingsSheetView
import com.vasthread.webviewtv.widget.UiLayout
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

	companion object {
		private const val TAG = "MainActivity"
		private const val KEY_LAST_CHANNEL = "last_channel"
		private const val KEY_LAST_QUALITY = "last_quality"
		private const val KEY_ACTIVE_TAB = "active_tab"
		private const val KEY_FAVORITES = "favorites"
		private const val KEY_PROVINCE = "province"
		private const val KEY_INVERT_SWITCH = "invert_switch"
		private const val KEY_AUTO_UPDATE = "auto_update"
		private const val KEY_HW_RENDER = "hw_render"
		private const val SHEET_TIMEOUT = 8000L
		private const val EXIT_CONFIRM_WINDOW = 2000L
		private const val DIGIT_INPUT_TIMEOUT = 1200L
		private const val LONG_PRESS_OK_DELAY = 650L
		private const val RESTORE_VERIFY_WINDOW = 90000L
		private const val RESTORE_VERIFY_FIRST_DELAY = 10000L
		private const val RESTORE_VERIFY_INTERVAL = 5000L
		private const val RESTORE_SWITCH_GRACE = 12000L

		private enum class UiMode { STANDARD, CHANNELS, QUALITY, SETTINGS }

		private val OPERATION_KEYS = arrayOf(
			KeyEvent.KEYCODE_DPAD_UP,
			KeyEvent.KEYCODE_DPAD_DOWN,
			KeyEvent.KEYCODE_DPAD_LEFT,
			KeyEvent.KEYCODE_DPAD_RIGHT,
			KeyEvent.KEYCODE_DPAD_CENTER,
			KeyEvent.KEYCODE_ENTER,
			KeyEvent.KEYCODE_MENU,
			KeyEvent.KEYCODE_BACK
		)
	}

	private lateinit var playerView: ChannelPlayerView
	private lateinit var mainLayout: FrameLayout
	private lateinit var uiLayout: UiLayout
	private lateinit var channelSheet: ChannelSheetView
	private lateinit var qualitySheet: QualitySheetView
	private lateinit var settingsSheet: SettingsSheetView
	private lateinit var updateManager: UpdateManager

	private var lastChannel = Channels.DEFAULT_CHANNEL
	private var lastQuality = Channels.DEFAULT_QUALITY
	private var activeTab = Channels.TAB_ALL
	private var province: String? = null
	private var invertSwitch = false
	private var autoUpdate = true
	private var hwRender = true
	private var scriptToastShown = false
	private var restoreStarted = false
	private var restoreVerifyUntil = 0L
	private var lastRestoreSwitchAt = 0L
	private val restoreVerifyAction = Runnable { verifyRestore() }
	private var lastBackAt = 0L

	private val digitBuffer = StringBuilder()
	private val digitApplyAction = Runnable { applyDigitBuffer() }

	private var longPressOkFired = false
	private val longPressOkAction = Runnable {
		longPressOkFired = true
		val name = channelSheet.focusedChannel()
		if (name.isNotEmpty()) toggleFavorite(name)
	}

	private var uiMode = UiMode.STANDARD
		set(value) {
			if (field == value) return
			field = value
			when (value) {
				UiMode.CHANNELS -> {
					qualitySheet.visibility = View.GONE
					channelSheet.open(activeTab, lastChannel, favorites(), province)
					repostCloseAction()
				}
				UiMode.QUALITY -> {
					channelSheet.visibility = View.GONE
					settingsSheet.visibility = View.GONE
					qualitySheet.open(lastQuality)
					repostCloseAction()
				}
				UiMode.SETTINGS -> {
					channelSheet.visibility = View.GONE
					qualitySheet.visibility = View.GONE
					settingsSheet.open(invertSwitch, autoUpdate, WebKernel.isX5(this), kernelNoteText(), hwRender)
					repostCloseAction()
				}
				UiMode.STANDARD -> {
					mainLayout.removeCallbacks(closeSheetAction)
					channelSheet.visibility = View.GONE
					qualitySheet.visibility = View.GONE
					settingsSheet.visibility = View.GONE
					playerView.requestFocus()
				}
			}
		}

	private val closeSheetAction = Runnable { uiMode = UiMode.STANDARD }

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		loadState()
		setupUi()
		setupListeners()
		updateManager = UpdateManager(this)
		loadProvince()
	}

	@Suppress("DEPRECATION")
	private fun setupUi() {
		setContentView(R.layout.activity_main)
		mainLayout = findViewById(R.id.mainLayout)
		uiLayout = findViewById(R.id.uiLayout)
		playerView = findViewById(R.id.player)
		channelSheet = findViewById(R.id.channelSheet)
		qualitySheet = findViewById(R.id.qualitySheet)
		settingsSheet = findViewById(R.id.settingsSheet)

		window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
			View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
			View.SYSTEM_UI_FLAG_FULLSCREEN or
			View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
			View.SYSTEM_UI_FLAG_LAYOUT_STABLE
		window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
			WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
	}

	private fun setupListeners() {
		playerView.leftTapCallback = {
			if (uiMode == UiMode.STANDARD) uiMode = UiMode.CHANNELS
		}
		playerView.rightTapCallback = {
			if (uiMode == UiMode.STANDARD) uiMode = UiMode.QUALITY
		}
		playerView.swipeNextCallback = {
			if (uiMode == UiMode.STANDARD) switchChannelByStep(forward = !invertSwitch)
		}
		playerView.swipePrevCallback = {
			if (uiMode == UiMode.STANDARD) switchChannelByStep(forward = invertSwitch)
		}
		playerView.onPageReady = {
			restoreIfNeeded()
		}
		playerView.onScriptReady = {
			if (!scriptToastShown) {
				scriptToastShown = true
				// 内核信息合并在这里一次性告知(不在启动黑屏期单独弹 toast)
				toast("已连接央视频 · ${kernelShortText()}")
			}
			// 脚本就绪后再发恢复指令(此时 window.__WVT__ 一定已建立);
			// 仅靠页面就绪+固定延时会在慢冷启动(电视)下静默丢失指令
			restoreIfNeeded()
		}
		playerView.onChannelsDetected = { json ->
			// 页面频道检测: 更新库中频道可见性(备用卫视检测到即显示)
			runCatching {
				val arr = JSONArray(json)
				val names = (0 until arr.length()).map { arr.optString(it) }
				Channels.setDetected(names)
				channelSheet.refresh()
			}
		}
		playerView.onFirstFrame = {
			// 首帧就绪后延迟检查更新, 不打断观赏(需开启自动更新)
			mainLayout.postDelayed({ if (autoUpdate) updateManager.checkAndPrompt() }, 5000)
		}
		// 版权限制(v2.4.6): 页面已直出版权提示并保持显示(保活层钉住),
		// 不再弹底部文字提示; 版权态下清晰度切换被直接拦截
		playerView.onPlaybackStutter = {
			toast("画面卡顿？可在清晰度里换一档试试")
		}
		// 恢复最终超时(JS 90s 耗尽): 失败可见, 不再静默停留默认频道
		playerView.onRestoreFailed = {
			toast("恢复上次频道超时（页面加载过慢），已停留默认频道，可手动选台")
		}
		channelSheet.callback = object : ChannelSheetView.Callback {
			override fun onChannelSelected(name: String, tab: Int) {
				activeTab = tab
				switchTo(name)
				uiMode = UiMode.STANDARD
			}

			override fun onFavoriteToggle(name: String) {
				toggleFavorite(name)
			}
		}
		channelSheet.onDismissCallback = { uiMode = UiMode.STANDARD }
		qualitySheet.callback = object : QualitySheetView.Callback {
			override fun onQualitySelected(label: String) {
				// 版权受限节目: 忽略清晰度切换(页面不会响应, 原实现会卡在"正在切换中")
				if (playerView.isCopyrightBlocked()) {
					toast("当前节目受版权限制，无法切换清晰度")
					uiMode = UiMode.STANDARD
					return
				}
				lastQuality = label
				saveState()
				playerView.setQuality(label)
				channelSheet.setCurrent(lastChannel)
				toast("已切换为 $label")
				uiMode = UiMode.STANDARD
			}

			override fun onSettingsClick() {
				uiMode = UiMode.SETTINGS
			}
		}
		qualitySheet.onDismissCallback = { uiMode = UiMode.STANDARD }

		// ---- 设置弹窗 ----
		settingsSheet.callback = object : SettingsSheetView.Callback {
			override fun onInvertSwitchChanged(invert: Boolean) {
				invertSwitch = invert
				preference.edit().putBoolean(KEY_INVERT_SWITCH, invert).apply()
				toast(if (invert) "上下键已反转" else "上下键已恢复正常")
			}

			override fun onAutoUpdateChanged(enabled: Boolean) {
				autoUpdate = enabled
				preference.edit().putBoolean(KEY_AUTO_UPDATE, enabled).apply()
				toast(if (enabled) "已开启自动更新" else "已关闭自动更新")
			}

			override fun onHwRenderChanged(enabled: Boolean) {
				hwRender = enabled
				preference.edit().putBoolean(KEY_HW_RENDER, enabled).apply()
				playerView.applyHwRender(enabled)
				toast(if (enabled) "已开启硬件加速渲染（GPU）" else "已切换软件渲染（CPU 渲染兑底，画面改动后立即生效）")
			}

				override fun onCheckUpdateClick() {
				updateManager.checkManual()
			}

				override fun onKernelChanged(x5: Boolean) {
				WebKernel.setX5(this@MainActivity, x5)
				toast(if (x5) "已选择腾讯 X5 内核，重启应用后生效（首次需联网下载内核）" else "已选择系统内核，重启应用后生效")
			}
			}
		settingsSheet.onDismissCallback = { uiMode = UiMode.STANDARD }
	}

	private fun startPlayerIfNeeded() {
		playerView.start()
	}

	/** 设置页"播放内核"行的状态说明(含 X5 内核版本/下载进度) */
	private fun kernelNoteText(): String {
		if (!WebKernel.isX5(this)) {
			return "默认系统内核；老设备(如 Android 6.0 老电视)可选腾讯 X5。切换后重启应用生效。"
		}
		val ver = x5VersionOrZero()
		return when {
			WebKernel.x5Ready -> "腾讯 X5 内核已生效${if (ver > 0) "（v$ver）" else ""}。若播放异常可在设置中切回系统内核。"
			WebKernel.x5Progress in 0..99 ->
				"腾讯 X5 内核下载中 ${WebKernel.x5Progress}%（完成前自动使用系统内核，完成后重启应用生效）。"
			WebKernel.x5ErrorCode >= 0 ->
				"腾讯 X5 内核下载失败（错误码 ${WebKernel.x5ErrorCode}），请检查网络后重启应用重试。"
			ver > 0 -> "腾讯 X5 内核已安装（v$ver），重启应用后生效。"
			else -> "腾讯 X5 内核未就绪，当前自动使用系统内核（不影响播放）。可在设置底部「X5 内核管理」手动安装线上内核。"
		}
	}

	/** 当前内核短文案(合并进"已连接央视频"提示) */
	private fun kernelShortText(): String {
		if (!WebKernel.isX5(this)) return "系统内核"
		val ver = x5VersionOrZero()
		return when {
			WebKernel.x5Ready -> if (ver > 0) "腾讯 X5 v$ver" else "腾讯 X5"
			ver > 0 -> "腾讯 X5 v$ver 准备中"
			else -> "腾讯 X5 准备中"
		}
	}

	/** 获取 X5 内核版本号(0=未安装/未知) */
	private fun x5VersionOrZero(): Int = try {
		com.tencent.smtt.sdk.QbSdk.getTbsVersion(this)
	} catch (t: Throwable) {
		0
	}

	/** 启动恢复: 切回上次频道/清晰度。
	 * 双触发: 脚本就绪(优先, __WVT__ 必已建立)与页面就绪(兑底);
	 * restoreStarted 保证整生命周期只执行一次。
	 * 慢冷启动(电视无后台留存)下脚本注入可能晚于页面就绪, 单靠页面
	 * 就绪+固定 500ms 会在脚本尚未建立时静默丢失恢复指令——表现即
	 * “画面停默认 CCTV1, 列表/上下台却按记忆台走”(两套状态不对应)。 */
	private fun restoreIfNeeded() {
		if (restoreStarted) return
		if (lastChannel == Channels.DEFAULT_CHANNEL && lastQuality == Channels.DEFAULT_QUALITY) return
		restoreStarted = true
		playerView.restore(lastChannel, qualityShort(lastQuality))
		// 原生巡检回路兜底: 点击落空/页面初始化晚到重置回默认/文档重载
		// 都会表现为页面选中台与记忆台不符, 巡检发现后重发切换
		lastRestoreSwitchAt = System.currentTimeMillis()
		restoreVerifyUntil = lastRestoreSwitchAt + RESTORE_VERIFY_WINDOW
		mainLayout.removeCallbacks(restoreVerifyAction)
		mainLayout.postDelayed(restoreVerifyAction, RESTORE_VERIFY_FIRST_DELAY)
	}

	/** 启动恢复巡检(v2.4.10): 启动后 90s 内每 5s 读页面选中台,
	 * 与记忆台不符且距上次重发 >12s 时重发切换(电视切台需 8~10s,
	 * 间隔过短会打断在途加载)。用户手动换台后 lastChannel 跟随,
	 * 巡检目标同步更新, 不会与用户操作对抗。 */
	private fun verifyRestore() {
		if (System.currentTimeMillis() > restoreVerifyUntil) return
		playerView.currentChannel { name ->
			if (System.currentTimeMillis() > restoreVerifyUntil) return@currentChannel
			val now = System.currentTimeMillis()
			if (!name.isNullOrBlank() && !normName(name).contains(normName(lastChannel)) &&
				now - lastRestoreSwitchAt > RESTORE_SWITCH_GRACE) {
				lastRestoreSwitchAt = now
				playerView.switchChannel(lastChannel, qualityShort(lastQuality))
			}
			mainLayout.postDelayed(restoreVerifyAction, RESTORE_VERIFY_INTERVAL)
		}
	}

	/** 名称归一化(与 JS/Channels 一致): 去空白/全角括号转半角/大写 */
	private fun normName(s: String): String = s.replace(Regex("\\s+"), "")
		.replace("（", "(").replace("）", ")").uppercase()

	// ---------------- 状态持久化 ----------------

	private fun saveState() {
		preference.edit()
			.putString(KEY_LAST_CHANNEL, lastChannel)
			.putString(KEY_LAST_QUALITY, lastQuality)
			.putInt(KEY_ACTIVE_TAB, activeTab)
			.apply()
	}

	private fun loadState() {
		runCatching {
			preference.getString(KEY_LAST_CHANNEL, null)?.let { name ->
				if (Channels.ALL.any { it.name == name }) lastChannel = name
			}
			preference.getString(KEY_LAST_QUALITY, null)?.let { q ->
				if (Channels.QUALITIES.any { it.startsWith(q.substringBefore(' ')) }) lastQuality = q
			}
			activeTab = preference.getInt(KEY_ACTIVE_TAB, Channels.TAB_ALL)
			if (activeTab == Channels.TAB_FAVORITE && favorites().isEmpty()) activeTab = Channels.TAB_ALL
			province = preference.getString(KEY_PROVINCE, null)
			invertSwitch = preference.getBoolean(KEY_INVERT_SWITCH, false)
			autoUpdate = preference.getBoolean(KEY_AUTO_UPDATE, true)
			hwRender = preference.getBoolean(KEY_HW_RENDER, true)
		}
	}

	private fun favorites(): Set<String> =
		preference.getStringSet(KEY_FAVORITES, emptySet())?.toSet() ?: emptySet()

	private fun saveFavorites(set: Set<String>) {
		preference.edit().putStringSet(KEY_FAVORITES, set).apply()
	}

	private fun toggleFavorite(name: String) {
		val set = favorites().toMutableSet()
		val added = if (set.contains(name)) {
			set.remove(name)
			false
		} else {
			set.add(name)
			true
		}
		saveFavorites(set)
		channelSheet.setFavorites(set, province)
		toast(if (added) "已收藏 $name" else "已取消收藏 $name")
	}

	/** 根据公网 IP 自动识别省份, 用于卫视地区优先 */
	private fun loadProvince() {
		Thread {
			try {
				val conn = URL("https://myip.ipip.net").openConnection() as HttpURLConnection
				conn.connectTimeout = 4000
				conn.readTimeout = 4000
				conn.setRequestProperty("User-Agent", "curl/8.0")
				val text = conn.inputStream.bufferedReader().use { it.readText() }
				conn.disconnect()
				// 格式: 当前 IP：x.x.x.x  来自于：中国 江苏 南京  电信
				val match = Regex("中国\\s+([\\u4e00-\\u9fa5]{2,8}?)\\s").find(text)
				val p = match?.groupValues?.get(1)
				if (!p.isNullOrBlank() && p != province) {
					province = p
					preference.edit().putString(KEY_PROVINCE, p).apply()
					runOnUiThread {
						channelSheet.setFavorites(favorites(), province)
						Log.i(TAG, "Province detected: $p")
					}
				}
			} catch (e: Exception) {
				Log.w(TAG, "loadProvince failed: ${e.message}")
			}
		}.start()
	}

	// ---------------- 频道切换 ----------------

	private fun switchTo(name: String) {
		if (name == lastChannel) {
			// 同一频道: 只提示
			toastChannel(name)
			return
		}
		lastChannel = name
		saveState()
		// 换台时跟随当前清晰度(页面切台会重置回蓝光, 起播后自动切回)
		playerView.switchChannel(name, qualityShort(lastQuality))
		channelSheet.setCurrent(name)
		toastChannel(name)
	}

	private fun switchChannelByStep(forward: Boolean) {
		val list = channelSheet.channelsOf(activeTab)
		if (list.isEmpty()) {
			toast("当前列表为空, 请先添加收藏")
			return
		}
		val next = Channels.nextInList(list, lastChannel, forward) ?: return
		switchTo(next.name)
	}

	private fun applyDigitBuffer() {
		val buffer = digitBuffer.toString()
		digitBuffer.setLength(0)
		if (buffer.isEmpty()) return
		val number = buffer.toIntOrNull() ?: return
		val channel = Channels.byNumber(number)
		if (channel == null) {
			toast("没有编号 $number 的频道")
			return
		}
		activeTab = channel.category
		switchTo(channel.name)
		uiMode = UiMode.STANDARD
	}

	private fun handleDigit(keyCode: Int): Boolean {
		val digit = keyCode - KeyEvent.KEYCODE_0
		if (digit < 0 || digit > 9) return false
		if (digitBuffer.length >= 3) digitBuffer.setLength(0)
		digitBuffer.append(digit)
		toast("选台: ${digitBuffer}")
		mainLayout.removeCallbacks(digitApplyAction)
		mainLayout.postDelayed(digitApplyAction, DIGIT_INPUT_TIMEOUT)
		return true
	}

	// ---------------- 生命周期 ----------------

	override fun onResume() {
		super.onResume()
		startPlayerIfNeeded()
		playerView.playVideo()
		playerView.requestFocus()
	}

	override fun onPause() {
		super.onPause()
		uiMode = UiMode.STANDARD
		playerView.pauseVideo()
		mainLayout.removeCallbacks(restoreVerifyAction)
		restoreVerifyUntil = 0L
		saveState()
	}

	override fun onWindowFocusChanged(hasFocus: Boolean) {
		super.onWindowFocusChanged(hasFocus)
		if (hasFocus) {
			playerView.requestFocus()
		}
	}

	@Deprecated("Deprecated in Java")
	@Suppress("DEPRECATION")
	override fun onBackPressed() {
		// 交由 dispatchKeyEvent 统一处理
	}

	override fun dispatchTouchEvent(event: MotionEvent): Boolean {
		repostCloseAction()
		return super.dispatchTouchEvent(event)
	}

	@SuppressLint("RestrictedApi")
	override fun dispatchKeyEvent(event: KeyEvent): Boolean {
		if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
			repostCloseAction()
		}
		val keyCode = event.keyCode
		val isActionUp = event.action == KeyEvent.ACTION_UP

		// 数字键选台(播放态与换台弹窗内均可用)
		if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
			if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
				return handleDigit(keyCode)
			}
			return true
		}

		// 换台弹窗打开
		if (uiMode == UiMode.CHANNELS && channelSheet.visibility == View.VISIBLE) {
			if (keyCode == KeyEvent.KEYCODE_BACK && isActionUp) {
				uiMode = UiMode.STANDARD
				return true
			}
			// OK 键: 长按收藏, 短按播放
			if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
				if (channelSheet.focusedChannel().isEmpty()) {
					return super.dispatchKeyEvent(event)
				}
				if (event.action == KeyEvent.ACTION_DOWN) {
					if (!isActionUp && event.repeatCount == 0) {
						longPressOkFired = false
						mainLayout.removeCallbacks(longPressOkAction)
						mainLayout.postDelayed(longPressOkAction, LONG_PRESS_OK_DELAY)
					}
					return true
				}
				if (isActionUp) {
					mainLayout.removeCallbacks(longPressOkAction)
					if (!longPressOkFired) channelSheet.selectFocused()
					return true
				}
			}
			return super.dispatchKeyEvent(event)
		}

		// 清晰度弹窗打开
		if (uiMode == UiMode.QUALITY && qualitySheet.visibility == View.VISIBLE) {
			if (keyCode == KeyEvent.KEYCODE_BACK && isActionUp) {
				qualitySheet.dismiss()
				return true
			}
			return super.dispatchKeyEvent(event)
		}

		// 设置弹窗打开: BACK 关闭(内核选择层打开时先关它), 其余交由焦点导航
		if (uiMode == UiMode.SETTINGS && settingsSheet.visibility == View.VISIBLE) {
			if (keyCode == KeyEvent.KEYCODE_BACK && isActionUp) {
				if (!settingsSheet.handleBack()) settingsSheet.dismiss()
				return true
			}
			return super.dispatchKeyEvent(event)
		}

		// 播放态(遮罩下)的按键
		when {
			keyCode == KeyEvent.KEYCODE_BACK && isActionUp -> {
				val now = System.currentTimeMillis()
				if (now - lastBackAt < EXIT_CONFIRM_WINDOW) {
					finish()
				} else {
					lastBackAt = now
					toast("再按一次返回键退出")
				}
				return true
			}
			isActionUp && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) -> {
				uiMode = UiMode.CHANNELS
				return true
			}
			isActionUp && keyCode == KeyEvent.KEYCODE_MENU -> {
				uiMode = UiMode.QUALITY
				return true
			}
			// 下键 = 往下播放(下一个), 上键 = 往上播放(上一个); 可在设置中反转
			isActionUp && keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> {
				switchChannelByStep(forward = !invertSwitch)
				return true
			}
			isActionUp && keyCode == KeyEvent.KEYCODE_DPAD_UP -> {
				switchChannelByStep(forward = invertSwitch)
				return true
			}
		}
		return if (OPERATION_KEYS.contains(keyCode)) true else super.dispatchKeyEvent(event)
	}

	private fun repostCloseAction() {
		mainLayout.removeCallbacks(closeSheetAction)
		if (uiMode == UiMode.CHANNELS || uiMode == UiMode.QUALITY || uiMode == UiMode.SETTINGS) {
			mainLayout.postDelayed(closeSheetAction, SHEET_TIMEOUT)
		}
	}

	private fun qualityShort(label: String) = label.substringBefore(' ')

	private fun toastChannel(name: String) {
		val channel = Channels.ALL.firstOrNull { it.name == name }
		toast(if (channel != null) "(${channel.number}) $name" else name)
	}

	private var toast: Toast? = null

	@SuppressLint("ShowToast")
	private fun toast(message: String) {
		runOnUiThread {
			toast?.cancel()
			toast = Toast.makeText(this, message, Toast.LENGTH_SHORT).also { it.show() }
		}
	}
}