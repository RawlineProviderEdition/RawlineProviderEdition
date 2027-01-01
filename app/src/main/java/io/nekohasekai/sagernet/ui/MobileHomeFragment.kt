package app.rawline.mobile.ui

import app.rawline.mobile.utils.ru

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.DragEvent
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.lifecycleScope
import app.rawline.mobile.ui.MobileAlertDialogBuilder as MobileAlertDialogBuilder
import app.rawline.mobile.bg.test.TestSpec
import app.rawline.mobile.ui.profiles.ProfileTests
import app.rawline.mobile.ui.test.CompoundTestDialog
import app.rawline.mobile.ui.test.ServiceCheckDialog
import app.rawline.mobile.ui.test.TestSessionClient
import androidx.room.InvalidationTracker
import app.rawline.mobile.R
import app.rawline.mobile.Key
import app.rawline.mobile.Action
import app.rawline.mobile.BuildConfig
import app.rawline.mobile.TrafficFormat
import app.rawline.mobile.SagerNet
import app.rawline.mobile.database.*
import app.rawline.mobile.group.SubscriptionClient
import app.rawline.mobile.group.SubscriptionQueue
import app.rawline.mobile.ktx.confirmAction
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.policy.SubscriptionAccessPolicy
import app.rawline.mobile.ui.profile.profileSettingsIntent
import app.rawline.mobile.update.UpdateActivity
import app.rawline.mobile.update.UpdateDiscovery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import app.rawline.mobile.ktx.snackbar
import kotlinx.coroutines.withContext

/** Marks the state cell standing in a removed mode switch's place. */
private const val SWITCH_CELL = "switchCell"
/** Servers drawn before a subscription is shown (more than a screen of them), and how many follow in each frame. */
private const val FIRST_ROWS = 16
private const val ROWS_PER_FRAME = 4

/** Mobile dashboard backed by the existing Room repositories and subscription queue. */
class MobileHomeFragment : ToolbarFragment() {
    private var nativeConnection:app.rawline.mobile.bg.carrier.NativeConnectionStatus.Snapshot?=null
    private var nativeTest:app.rawline.mobile.bg.carrier.NativeConnectionStatus.Snapshot?=null
    private var nativeReceiverRegistered=false
    private val nativeStatusReceiver=object:android.content.BroadcastReceiver() {
        override fun onReceive(context:Context,intent:Intent) {
            val stage=runCatching { app.rawline.mobile.bg.carrier.NativeConnectionStage.valueOf(intent.getStringExtra("stage").orEmpty()) }.getOrNull() ?: return
            val snapshot=app.rawline.mobile.bg.carrier.NativeConnectionStatus.Snapshot(intent.getLongExtra("profileId",0),stage,
                intent.getIntExtra("active",0),intent.getIntExtra("total",0))
            if(intent.getBooleanExtra("testing",false)) nativeTest=snapshot else nativeConnection=snapshot
            updateState()
        }
    }
    // Palette preferences live in SQLite. Read them once per refresh, never once per widget/server.
    private var blue = Color.rgb(87,190,229)
    private var surface = Color.rgb(49,51,54)
    private var muted = Color.rgb(173,182,191)
    private var foregroundColor = Color.rgb(231,234,237)
    private var toolbarColor = Color.rgb(34,35,37)
    private var backgroundColor = Color.rgb(30,30,30)
    private fun readPalette() {
        blue=MobilePalette.accent(requireContext());surface=MobilePalette.surface;muted=MobilePalette.muted
        foregroundColor=MobilePalette.text;toolbarColor=MobilePalette.toolbar;backgroundColor=MobilePalette.background
    }
    private var content: LinearLayout? = null
    private var power: TextView? = null
    private var currentCheck: TextView? = null
    private var updatesTile: ImageButton? = null
    private var homeTitle: TextView? = null
    private var modeSwitches: Map<String,androidx.appcompat.widget.SwitchCompat> = emptyMap()
    private fun controlAtBottom()=MobileHomeLayout.controlBottom
    private fun chipAtBottom()=MobileHomeLayout.chipBottom
    private fun chipNearList()=MobileHomeLayout.chipNearList
    private fun homeSwitchesOn()=DataStore.configurationStore.getString("qmobileHomeControl")=="switches"
    /** A switch starts or stops its own mode; turning on the other one moves the running connection over. */
    private fun pickMode(mode: String) {
        val target=app.rawline.mobile.ui.settings.ServiceModes.ofSwitch(mode)
        val state=DataStore.serviceState
        if(powerCovered() || state==app.rawline.mobile.bg.BaseService.State.Stopping) return
        if(mode!=Key.MODE_VPN) {
            val activeManaged = pickerGroups.firstOrNull { it.id == renderedGroupId }?.let { SubscriptionAccessPolicy.isManaged(it) } == true
            if(activeManaged) {
                Toast.makeText(requireContext(), R.string.managed_by_provider, Toast.LENGTH_SHORT).show()
                updateState()
                return
            }
        }
        if(state.canStop) {
            host().modeSwitch.request(DataStore.serviceMode, target)
            SagerNet.stopService()
        } else {
            host().modeSwitch.cancel()
            app.rawline.mobile.ui.settings.ServiceModes.store(requireContext(),target)
            host().toggleService()
        }
    }
    /** A dot in the accent colour on the updates tile while a newer version is offered. */
    private fun updateUpdatesBadge() {
        val tile=updatesTile ?: return
        val offered=DataStore.updateCheckAuto && UpdateDiscovery.available.value!=null
        tile.foreground=if(!offered) null else object:android.graphics.drawable.Drawable() {
            private val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color=MobilePalette.accent(tile.context) }
            override fun draw(canvas: android.graphics.Canvas) {
                val r=dp(4).toFloat()
                canvas.drawCircle(bounds.right-r-dp(5),bounds.top+r+dp(5),r,paint)
            }
            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
            @Deprecated("Deprecated in Java") override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
        }
    }
    private var geoBanner: LinearLayout? = null
    private var geoStatus: TextView? = null
    private var geoProgress: ProgressBar? = null
    private var geoCheck: ImageView? = null
    private fun updateGeoStatus() {
        val states = app.rawline.mobile.route.ProviderGeoAssets.states.value.values
        val active = states.firstOrNull { !it.complete } ?: states.lastOrNull()
        slideGeoBanner(active != null)
        geoProgress?.visibility = if (active != null && !active.complete && active.error.isBlank()) View.VISIBLE else View.GONE
        geoCheck?.visibility = if (active?.complete == true) View.VISIBLE else View.GONE
        geoStatus?.apply {
            text = when {
                active == null -> ""
                active.error.isNotBlank() -> active.error
                active.complete -> getString(R.string.provider_geo_complete)
                else -> getString(R.string.provider_geo_loading) + " " + active.file + if (active.total > 0) "\n${active.bytes * 100 / active.total}% · " + android.text.format.Formatter.formatShortFileSize(requireContext(),active.bytes) + " / " + android.text.format.Formatter.formatShortFileSize(requireContext(),active.total) else ""
            }
        }
    }
    private var geoSlide: android.animation.ValueAnimator? = null
    /** Appearing or leaving, the banner changes height gradually: the list under it never jumps. */
    private fun slideGeoBanner(show: Boolean) {
        val banner=geoBanner ?: return
        if(show==(banner.visibility==View.VISIBLE) && geoSlide==null) return
        geoSlide?.cancel()
        val width=(banner.parent as? View)?.width ?: 0
        if(width==0 || !banner.isAttachedToWindow) { banner.visibility=if(show) View.VISIBLE else View.GONE;return }
        banner.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.AT_MOST),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
        val full=banner.measuredHeight
        val from=if(banner.visibility==View.VISIBLE) banner.height else 0
        banner.visibility=View.VISIBLE
        geoSlide=android.animation.ValueAnimator.ofInt(from,if(show) full else 0).apply {
            duration=220;interpolator=android.view.animation.PathInterpolator(.2f,0f,0f,1f)
            addUpdateListener { banner.layoutParams=banner.layoutParams.apply { height=it.animatedValue as Int };banner.alpha=(it.animatedValue as Int).toFloat()/full.coerceAtLeast(1) }
            addListener(object: android.animation.AnimatorListenerAdapter() {
                private var cancelled=false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled=true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if(cancelled) return
                    geoSlide=null
                    banner.layoutParams=banner.layoutParams.apply { height=ViewGroup.LayoutParams.WRAP_CONTENT };banner.alpha=1f
                    banner.visibility=if(show) View.VISIBLE else View.GONE
                }
            })
            start()
        }
    }
    private var currentPing: String? = null
    private var currentPingConnectionAt = 0L
    private var currentTestArmed = false
    private var currentResultJob: Job? = null
    private var lastSubscriptionRefresh = 0L
    private var load: Job? = null
    private var refreshPending = false
    private val refreshSoon = Runnable { refresh() }
    /** A new subscription's first update writes its group and profiles many times in a row; one rebuild instead of a flicker. */
    private fun scheduleRefresh() { activity?.runOnUiThread { view?.run { removeCallbacks(refreshSoon); postDelayed(refreshSoon, 150) } } }
    /** An import writes from the service process, which Room's invalidation does not always report here. */
    private val groupListener = object : GroupRepo.Listener {
        private fun changed() {
            runningServerCache = null
            scheduleRefresh()
        }
        override suspend fun groupAdd(group: ProxyGroup) = changed()
        override suspend fun groupUpdated(group: ProxyGroup) = changed()
        override suspend fun groupRemoved(groupId: Long) = changed()
        override suspend fun groupUpdated(groupId: Long) = changed()
        override suspend fun groupsReordered() = changed()
    }
    private fun reorderActive(active: Boolean) {
        reordering=active
        if(active) load?.cancel() else {
            stopGroupScroll()
            groupStrip?.removeCallbacks(previewHoveredGroup)
            groupDragPreview.finish()?.let { groupScrollPositions[it.groupId]=it.scrollY }
            activeProfileDrag=null
            profileRows.values.forEach { (it.parent as? View)?.visibility=View.VISIBLE }
            if(!profileTransferPending) refresh()
        }
    }
    private var reordering=false
    private var groupReorder: MobileReorder?=null
    private val profileReorders=mutableMapOf<Long,MobileReorder>()
    private fun saveReorder(groupId: Long?, ids: List<Long>) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if(groupId==null) GroupRepo.setDisplayOrder(ids) else ProfileManager.setOrder(groupId,ids)
                }
            } finally { reorderActive(false) }
        }
    }
    private fun moveProfile(id: Long, groupId: Long, beforeId: Long? = null) {
        profileTransferPending=true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val index=withContext(Dispatchers.IO) {
                    ProfileManager.moveToGroup(listOf(id),groupId,beforeId)
                    GroupRepo.setCurrent(groupId)
                    SagerDatabase.proxyDao.getIdsByGroup(groupId).indexOf(id)
                }
                if(index>=0) { profilePages[groupId]=index/MobileProfilePaging.PAGE_SIZE;pendingMovedProfile=id }
            } catch (_: SecurityException) {
                Toast.makeText(requireContext(), R.string.managed_action_blocked, Toast.LENGTH_SHORT).show()
            }
            finally { profileTransferPending=false;reorderActive(false) }
        }
    }
    private val latencyViews=mutableMapOf<Long,FrameLayout>()
    /** Subscriptions whose description is shown whole; the rest show two lines, so a long one does not hide the servers. */
    private val openNotes = mutableSetOf<Long>()
    private val knownGroups = mutableSetOf<Long>()
    private var serverScrollView: ScrollView? = null
    /** The focused subscription's header: above the list, so that only the servers scroll. */
    private var serverHeader: FrameLayout? = null
    private val groupHeads=mutableMapOf<Long,View>()
    private var subscriptionTop: View? = null
    private var serverRows: LinearLayout? = null
    private var groupStrip: LinearLayout? = null
    private var groupStripScroll: HorizontalScrollView? = null
    private var groupLeftIndicator: ImageView? = null
    private var groupRightIndicator: ImageView? = null
    private var serverDropArea: FrameLayout? = null
    private var pendingMovedProfile: Long? = null
    private var renderedGroupOrder=emptyList<Long>()
    private val groupDragPreview=MobileGroupDrag()
    private var activeProfileDrag: MobileReorder? = null
    private var profileTransferPending=false
    private var groupDragX=0f
    private val previewHoveredGroup=Runnable {
        if(reordering && groupDragPreview.previewHovered()) refresh()
    }
    private fun hoverGroup(id: Long?) {
        if(!groupDragPreview.hover(id)) return
        groupStrip?.removeCallbacks(previewHoveredGroup)
        if(id!=null) groupStrip?.postDelayed(previewHoveredGroup,180)
    }
    private fun hoveredTab() {
        val scroll=groupStripScroll ?: return
        val x=scroll.scrollX+groupDragX
        val tab=groupStrip?.childrenList()?.firstOrNull { x>=it.left && x<it.right }
        hoverGroup(tab?.tag as? Long)
    }
    private fun updateGroupIndicators() {
        val scroll=groupStripScroll ?: return
        val left=scroll.canScrollHorizontally(-1)
        val right=scroll.canScrollHorizontally(1)
        groupLeftIndicator?.alpha=if(left) 1f else .35f
        groupRightIndicator?.alpha=if(right) 1f else .35f
    }
    private val groupScrollPositions=mutableMapOf<Long,Int>()
    private var renderedGroupId=0L
    private var serverScrollRestorePending = false
    private var groupScrollDirection=0
    private val scrollGroups=object:Runnable {
        override fun run() {
            val scroll=groupStripScroll ?: return
            if(!reordering || groupScrollDirection==0) return
            scroll.scrollBy(dp(9)*groupScrollDirection,0)
            hoveredTab()
            scroll.postOnAnimation(this)
        }
    }
    private fun stopGroupScroll() {
        groupScrollDirection=0
        groupStripScroll?.removeCallbacks(scrollGroups)
    }
    private fun followGroupDrag(zone: View,event: DragEvent) {
        val scroll=groupStripScroll ?: return
        when(event.action) {
            DragEvent.ACTION_DRAG_ENTERED,DragEvent.ACTION_DRAG_LOCATION -> {
                val at=IntArray(2);zone.getLocationOnScreen(at)
                val viewport=IntArray(2);scroll.getLocationOnScreen(viewport)
                val x=at[0]+event.x-viewport[0]
                groupDragX=x.coerceIn(0f,(scroll.width-1).coerceAtLeast(0).toFloat())
                hoveredTab()
                groupScrollDirection=when { x<dp(44) -> -1; x>scroll.width-dp(44) -> 1; else -> 0 }
                scroll.removeCallbacks(scrollGroups)
                if(groupScrollDirection!=0) scroll.postOnAnimation(scrollGroups)
            }
            DragEvent.ACTION_DRAG_EXITED,DragEvent.ACTION_DROP,DragEvent.ACTION_DRAG_ENDED -> {
                stopGroupScroll()
                hoverGroup(null)
            }
        }
    }
    private fun selectGroup(id: Long) {
        if(reordering || id==renderedGroupId) return
        chosenGroup=id
        groupScrollPositions[renderedGroupId]=serverScrollView?.scrollY ?: 0
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) { GroupRepo.setCurrent(id) }
            refresh()
        }
    }
    private fun sizeGroupTabs() {
        val strip=groupStrip ?: return
        val width=groupStripScroll?.width?.takeIf { it>0 } ?: return
        val visible=minOf(strip.childCount,3,maxOf(1,(width+dp(6))/(dp(144)+dp(6))))
        if(visible==0) return
        val tabWidth=(width-dp(6)*(visible-1))/visible
        strip.childrenList().forEachIndexed { index,tab ->
            val params=tab.layoutParams as LinearLayout.LayoutParams
            val gap=if(index==strip.childCount-1) 0 else dp(6)
            if(params.width!=tabWidth || params.marginEnd!=gap) {
                tab.layoutParams=params.apply { this.width=tabWidth;marginEnd=gap }
            }
        }
        strip.post { updateGroupIndicators() }
    }
    private fun renderGroupStrip(groups: List<ProxyGroup>, selected: Long, profiles: MobileReorder, reorder: MobileReorder) {
        val strip=groupStrip ?: return
        val scroll=groupStripScroll ?: return
        renderedGroupOrder=groups.map { it.id }
        listOfNotNull(groupLeftIndicator,groupRightIndicator).forEach {
            profiles.acceptFrom(it,false,::followGroupDrag,allowSameList=true) { _,_ -> }
        }
        if(reordering && groupDragPreview.origin!=null && strip.childCount==groups.size) {
            strip.childrenList().forEach { tab ->
                tab.isSelected=tab.tag==selected
                tab.background=tile(tab.isSelected)
                MobileFeedback.apply(tab)
            }
            updateGroupIndicators()
            return
        }
        val previous=scroll.scrollX
        val selectionChanged=renderedGroupId!=selected
        strip.removeAllViews()
        var active:View?=null
        groups.forEach { group ->
            val tab=LinearLayout(requireContext()).apply {
                orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL
                setPadding(dp(14),dp(8),dp(14),dp(8))
                background=tile(group.id==selected);isFocusable=true;isSelected=group.id==selected
                tag=group.id
                contentDescription=group.displayName()
                addView(text(group.displayName(),14f).apply {
                    setPadding(0,0,0,0);maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END
                },LinearLayout.LayoutParams(-1,-2))
                addView(text(getString(when {
                    group.isManaged -> R.string.managed_by_provider
                    group.isSubscription -> R.string.subscription
                    else -> R.string.group_basic
                }),10f,muted).apply {
                    setPadding(0,dp(2),0,0);maxLines=1
                },LinearLayout.LayoutParams(-1,-2))
                setOnClickListener { selectGroup(group.id) };MobileFeedback.apply(this)
            }
            strip.addView(tab,LinearLayout.LayoutParams(dp(144),dp(54)))
            reorder.bind(tab,tab,group.id)
            if(!group.isManaged) {
                profiles.acceptFrom(tab,group.id!=selected,::followGroupDrag,allowSameList=true) { id,_ -> moveProfile(id,group.id) }
            }
            if(group.id==selected) active=tab
        }
        sizeGroupTabs()
        reorder.prune()
        strip.doOnPreDraw {
            scroll.scrollTo(previous,0)
            if(selectionChanged) active?.let {
                scroll.smoothScrollTo((it.left-(scroll.width-it.width)/2).coerceAtLeast(0),0)
            }
            updateGroupIndicators()
        }
    }
    private var chromeKey: String? = null
    private fun tilesAtBottom()=MobileHomeLayout.tilesBottom
    /** Every tile, or only the corner ones. */
    private fun extendedTiles()=MobileHomeLayout.extendedTiles
    private data class ProfileContent(val id: Long, val type: String, val name: String?, val json: String)
    /** [ids] is the whole subscription in list order, [profiles] only the page on the screen. */
    private data class GroupContent(val group: ProxyGroup, val ids: List<Long>, val profiles: List<ProfileContent>, val collapsed: Boolean, val page: Int, val colors: List<Int>, val route: String = "", val warp: Set<Long> = emptySet(), val warpRoute: Boolean = false)
    private val groupViews = mutableMapOf<Long, Pair<GroupContent, View>>()
    private val profilePages = mutableMapOf<Long, Int>()
    private val refreshButtons = mutableMapOf<Long, ImageButton>()
    private var renderedSelectedProxy = Long.MIN_VALUE
    private var observer: InvalidationTracker.Observer? = null
    private var openSwipe: MobileSwipeTile? = null
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun tile(selected: Boolean = false): android.graphics.drawable.Drawable {
        return if(selected) MobilePalette.selectedShape(requireContext(),blue) else MobilePalette.rowShape(requireContext())
    }
    private fun text(value: String, size: Float = 16f, color: Int = foregroundColor) = TextView(requireContext()).apply {
        text = value; textSize = size; setTextColor(color)
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }
    private fun action(label: String, callback: () -> Unit) = text(label, 16f, blue).apply {
        gravity = Gravity.CENTER; minHeight = dp(48)
        isFocusable = true; setOnClickListener { callback() }
    }
    private fun iconAction(icon: Int, description: String, color: Int = Color.TRANSPARENT, callback: () -> Unit) = ImageButton(requireContext()).apply {
        setImageResource(icon); imageTintList=android.content.res.ColorStateList.valueOf(foregroundColor); setBackgroundColor(color); setPadding(dp(if(icon==R.drawable.ic_mobile_add) 14 else 12),dp(12),dp(if(icon==R.drawable.ic_mobile_add) 14 else 12),dp(12))
        contentDescription=description; setOnClickListener { callback() }
        if(color!=Color.TRANSPARENT) {
            background=MobilePalette.actionShape(context,color)
            imageTintList=android.content.res.ColorStateList.valueOf(color)
            MobileFeedback.apply(this)
            // A background's insets replace the view's padding.
            setPadding(dp(20),dp(12),dp(20),dp(12))
        } else MobileFeedback.apply(this, circle=true)
    }
    private fun subscriptionAction(icon: Int, description: String, callback: () -> Unit) =
        iconAction(icon, description, callback = callback).apply {
            background = MobilePalette.subscriptionActionShape(context)
            setPadding(dp(if (icon == R.drawable.ic_mobile_add) 11 else 9), dp(13), dp(if (icon == R.drawable.ic_mobile_add) 11 else 9), dp(13))
            if (icon == R.drawable.ic_mobile_refresh) {
                val glyph = drawable
                setImageDrawable(android.graphics.drawable.RotateDrawable().apply {
                    drawable = glyph
                    fromDegrees = 0f
                    toDegrees = 360f
                })
            }
        }
    private fun ImageButton.showUpdating(updating: Boolean) {
        val icon = drawable as? android.graphics.drawable.RotateDrawable ?: return
        val previous = tag as? android.animation.ObjectAnimator
        if (!updating) { previous?.cancel(); tag=null; icon.level=0; return }
        if (previous != null) return
        tag=android.animation.ObjectAnimator.ofInt(icon, "level", 0, 10_000).apply {
            duration=900;repeatCount=android.animation.ValueAnimator.INFINITE
            interpolator=android.view.animation.LinearInterpolator(); start()
        }
        addOnAttachStateChangeListener(object: View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {}
            override fun onViewDetachedFromWindow(view: View) { (view.tag as? android.animation.ObjectAnimator)?.cancel(); view.tag=null; view.rotation=0f }
        })
    }
    private fun updateSubscriptionButtons() {
        refreshButtons.forEach { (id, button) ->
            val updating=SubscriptionClient.states.value.containsKey(id)
            button.isEnabled=!updating; button.showUpdating(updating)
        }
    }
    /** The first flag in the server's name, or a globe. */
    /** No word broken across lines in a narrow box: the text shrinks, to 9 sp at the least, until its longest word fits. */
    private fun fitWords(view: TextView, size: Float) {
        fun fit() {
            val room=view.width-view.totalPaddingLeft-view.totalPaddingRight
            if(room<=0) return
            val paint=android.text.TextPaint(view.paint).apply { textSize=android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,size,resources.displayMetrics) }
            val longest=view.text.split(' ','\n').maxOfOrNull { paint.measureText(it) } ?: 0f
            val target=if(longest>room) (size*room/longest).coerceAtLeast(9f) else size
            if(kotlin.math.abs(view.textSize-android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,target,resources.displayMetrics))>.5f)
                view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP,target)
        }
        view.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> fit() }
        view.addTextChangedListener(object : android.text.TextWatcher { override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}; override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}; override fun afterTextChanged(s: android.text.Editable?) = fit() })
    }
    private fun flagBadge(displayName: String): ImageView {
        val found=MobileCountryFlags.first(displayName)?.value.orEmpty()
        val first=if(found.isNotEmpty()) found.codePointAt(0) else 0
        val second=if(found.length>Character.charCount(first)) found.codePointAt(Character.charCount(first)) else 0
        val country=first in 0x1f1e6..0x1f1ff && second in 0x1f1e6..0x1f1ff
        val countryCode=if(country) "${('a'.code+first-0x1f1e6).toChar()}${('a'.code+second-0x1f1e6).toChar()}" else ""
        val flag=(if(country) MobileCountryFlags.bitmap(requireContext(),countryCode) else null)
            ?: if(found.isNotEmpty()) MobileCountryFlags.emoji(requireContext(),found) else null
        return ImageView(requireContext()).apply {
            if(flag!=null) {
                setImageBitmap(flag);scaleType=ImageView.ScaleType.FIT_XY
                contentDescription="Flag: ${countryCode.uppercase(java.util.Locale.ROOT).ifEmpty { found }}"
            } else {
                setImageResource(R.drawable.ic_mobile_globe)
                imageTintList=android.content.res.ColorStateList.valueOf(muted)
                setPadding(dp(5),dp(5),dp(5),dp(5))
            }
            background=GradientDrawable().apply { setColor(toolbarColor);cornerRadius=dp(10).toFloat() };clipToOutline=true
            // White in a flag would melt into a light theme without an edge, and black into a dark one.
            if(flag!=null) foreground=GradientDrawable().apply { cornerRadius=dp(10).toFloat();setStroke(dp(1).coerceAtLeast(1),androidx.core.graphics.ColorUtils.setAlphaComponent(MobilePalette.muted,if(MobilePalette.light) 70 else 110)) }
        }
    }
    private var groupChip: TextView? = null
    private var groupTabs: View? = null
    private var pickerGroups: List<ProxyGroup> = emptyList()
    private var groupPickerSheet: MobileSheetDialog? = null
    private var sheetDown: TextView? = null
    private var sheetUp: TextView? = null
    private var sheetSpeed: View? = null
    private var lastDown = 0L
    private var lastUp = 0L
    private fun rateText(value: Long) = android.text.format.Formatter.formatShortFileSize(requireContext(),value)+"/s"
    private fun revealGroupTabs(show: Boolean) {
        val tabs=groupTabs ?: return
        android.animation.ValueAnimator.ofInt(tabs.height,if(show) dp(60) else 0).apply {
            duration=220;interpolator=android.view.animation.PathInterpolator(.2f,0f,0f,1f)
            addUpdateListener { tabs.layoutParams=tabs.layoutParams.apply { height=it.animatedValue as Int } }
            start()
        }
    }
    /** The new style's subscriptions: one sheet to switch between them, add one, or manage them. */
    private fun groupPicker() {
        if (groupPickerSheet != null || !isResumed) return
        val sheet=MobileSheetDialog(requireContext())
        groupPickerSheet = sheet
        sheet.setOnDismissListener { if (groupPickerSheet === sheet) groupPickerSheet = null }
        val current=renderedGroupId
        val body=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(16),dp(8),dp(16),dp(16)) }
        val handle=View(requireContext()).apply { background=GradientDrawable().apply { setColor(muted);cornerRadius=dp(2).toFloat() } }
        body.addView(handle,LinearLayout.LayoutParams(dp(36),dp(4)).apply { gravity=Gravity.CENTER_HORIZONTAL;bottomMargin=dp(14) })
        val list=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL }
        val scroller=androidx.core.widget.NestedScrollView(MobilePalette.scrollContext(requireContext())).apply { addView(list) }
        val drag=MobileReorder(list,scroller,{ reorderActive(it) },{ saveReorder(null,it) },{ first,second -> (first in pinnedGroups())==(second in pinnedGroups()) })
        var opened: MobileSwipeTile?=null
        pickerGroups.forEachIndexed { index,group ->
            val row=LinearLayout(requireContext()).apply {
                orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(60);setPadding(dp(16),dp(8),dp(12),dp(8))
                background=tile(group.id==current);isFocusable=true
                addView(text(group.displayName(),15f).apply { setTypeface(typeface,Typeface.BOLD);setPadding(0,0,0,dp(2));maxLines=3;ellipsize=android.text.TextUtils.TruncateAt.END })
                addView(text(getString(when {
                    group.isManaged -> R.string.managed_by_provider
                    group.isSubscription -> R.string.subscription
                    else -> R.string.group_basic
                }),12f,muted).apply { setPadding(0,0,0,0) })
                setOnClickListener { sheet.dismiss();selectGroup(group.id) }
                MobileFeedback.apply(this)
            }
            val swipe=MobileSwipeTile(requireContext(),row,{ listOfNotNull(
                if (SubscriptionAccessPolicy.canCopyOrShareSubscriptionUrl(group) || SubscriptionAccessPolicy.canExportServerConfig(group)) {
                    iconAction(R.drawable.ic_mobile_copy_outline,getString(R.string.action_copy),Color.rgb(60,132,190)) { opened?.let { shareGroup(group,it) } }
                } else null,
                iconAction(R.drawable.ic_mobile_delete,getString(R.string.qmobile_delete),Color.rgb(220,66,61)) {
                    val tile=opened
                    viewLifecycleOwner.lifecycleScope.launch {
                        val deleted=withContext(Dispatchers.IO) { GroupRepo.delete(group.id,groupAfterRemoval(renderedGroupOrder,group.id)) }
                        if(!deleted) { Toast.makeText(requireContext(),R.string.qmobile_delete_failed,Toast.LENGTH_LONG).show();tile?.closeActions() }
                        else {
                            list.removeView(tile);drag.prune()
                            if(list.childCount==0) sheet.dismiss()
                        }
                    }
                }) }).apply { onOpened={ tile -> opened?.takeIf { it!==tile }?.closeActions();opened=tile } }
            drag.bind(row,swipe,group.id)
            list.addView(swipe,LinearLayout.LayoutParams(-1,-2).apply { if(index>0) topMargin=dp(6) })
        }
        body.addView(scroller,LinearLayout.LayoutParams(-1,-2,1f))
        body.addView(LinearLayout(requireContext()).apply {
            isBaselineAligned=false
            fun action(label: String, callback: (View) -> Unit)=text(label,14f).apply {
                gravity=Gravity.CENTER;minHeight=dp(52);setPadding(dp(10),dp(8),dp(10),dp(8));background=tile();isFocusable=true
                setOnClickListener(callback);MobileFeedback.apply(this)
            }
            addView(action(getString(R.string.qmobile_add_group)) { sheet.dismiss();addSubscription() },LinearLayout.LayoutParams(0,-1,1f).apply { marginEnd=dp(6) })
            addView(action(getString(R.string.qmobile_manage_groups)) { sheet.dismiss();host().displayFragmentWithId(R.id.nav_group) },LinearLayout.LayoutParams(0,-1,1f).apply { marginStart=dp(6) })
        },LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(12) })
        sheet.setContentView(body)
        sheet.show()
    }
    /** The routing of the subscription in use, for the chip beside it; set off the main thread by refresh(). */
    private fun routeText(info: app.rawline.mobile.route.RouteSource.Info, xrayFull: Boolean = false)=RouteLabel.text(requireContext(),info,xrayFull)
    /** The card's routing line: every subscription, and a plain group only when it has a routing profile of its own. */
    private fun routeLabel(group: ProxyGroup, server: ProxyEntity?)=RouteLabel.of(requireContext(),group,server)
    /** The chip shows the routing the subscription in use really runs with. */
    private fun routeChipText(info: app.rawline.mobile.route.RouteSource.Info?): String? = when(info?.kind) {
        null -> null
        app.rawline.mobile.route.RouteSource.Kind.PROVIDER -> info.name
        app.rawline.mobile.route.RouteSource.Kind.PROVIDER_OFF -> getString(R.string.qmobile_route_chip_provider)
        else -> info.name
    }
    private fun openProviderRouting() {
        viewLifecycleOwner.lifecycleScope.launch {
            val (gid, details) = withContext(Dispatchers.IO) {
                val id = GroupRepo.currentId()
                val group = id.takeIf { it > 0L }?.let { GroupRepo.get(it) }
                app.rawline.mobile.ui.route.RouteQuickSwitch.managedRoutingTarget(group) ?: (id to false)
            }
            if (isAdded && gid > 0L) {
                startActivity(
                    Intent(requireContext(), ProviderRoutingActivity::class.java)
                        .putExtra("groupId", gid)
                        .putExtra("details", details)
                )
            }
        }
    }
    /** The provider's routing for the subscription in use again. */
    private fun useProviderRouting(name: String) {
        val gid=GroupRepo.currentId()
        viewLifecycleOwner.lifecycleScope.launch {
            app.rawline.mobile.ui.route.RouteQuickSwitch.useProvider(gid)
            refresh()
            snackbar(getString(R.string.qmobile_route_label_provider,name)).show()
        }
    }
    /** A client profile for the subscription in use, whose provider's routing goes off when it was deciding. */
    private fun useClientRoute(id: Long, name: String, locked: Boolean) {
        val gid=GroupRepo.currentId()
        viewLifecycleOwner.lifecycleScope.launch {
            val switch=app.rawline.mobile.ui.route.RouteQuickSwitch
            val kept=if(locked) switch.leaveProvider(gid,id) else switch.switchTo(id)
            refresh()
            snackbar(switch.switchedMessage(this@MobileHomeFragment,name,kept)).show()
        }
    }
    /** What decides the routing of the subscription in use above the profiles; the provider's own is chosen here too. */
    private fun routeSourceNotice(source: app.rawline.mobile.route.RouteSource.Info, close: () -> Unit)=LinearLayout(requireContext()).apply {
        // The card pads itself, as the rows under it do: text() padding on top set its text deeper than theirs.
        orientation=LinearLayout.VERTICAL;minimumHeight=dp(52);gravity=Gravity.CENTER_VERTICAL;setPadding(dp(16),dp(12),dp(16),dp(12));background=tile(source.providerLocked)
        val offered=source.provider.takeUnless { source.providerLocked }
        addView(text(offered?.let { getString(R.string.qmobile_route_label_provider,it) } ?: routeText(source),15f).apply { setTypeface(typeface,Typeface.BOLD);setPadding(0,0,0,0) })
        addView(text(getString(when { source.providerLocked -> R.string.qmobile_route_locked;offered!=null -> R.string.qmobile_route_offered;else -> R.string.qmobile_route_group_hint }),12f,muted).apply { setPadding(0,dp(4),0,0) })
        if(source.provider!=null) { isFocusable=true;setOnClickListener { close();if(offered!=null) useProviderRouting(offered) else openProviderRouting() };MobileFeedback.apply(this) }
    }
    /** The routing profiles as the subscriptions' sheet shows them: switch, add, manage; hold one to move it, in the same order as the routing settings. */
    private fun routePicker() {
        viewLifecycleOwner.lifecycleScope.launch {
            val (routes,source,managedTarget)=withContext(Dispatchers.IO) {
                val currentGroup = GroupRepo.get(GroupRepo.currentId())
                Triple(
                    RouteManager.usable(),
                    runCatching { app.rawline.mobile.route.RouteSource.of(currentGroup) }.getOrNull(),
                    app.rawline.mobile.ui.route.RouteQuickSwitch.managedRoutingTarget(currentGroup),
                )
            }
            if(!isAdded) return@launch
            if (managedTarget != null) {
                val (gid, details) = managedTarget
                startActivity(
                    Intent(requireContext(), ProviderRoutingActivity::class.java)
                        .putExtra("groupId", gid)
                        .putExtra("details", details)
                )
                return@launch
            }
            val sheet=MobileSheetDialog(requireContext())
            val locked=source?.providerLocked==true
            val body=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(16),dp(8),dp(16),dp(16)) }
            val handle=View(requireContext()).apply { background=GradientDrawable().apply { setColor(muted);cornerRadius=dp(2).toFloat() } }
            body.addView(handle,LinearLayout.LayoutParams(dp(36),dp(4)).apply { gravity=Gravity.CENTER_HORIZONTAL;bottomMargin=dp(14) })
            val list=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL }
            val scroller=androidx.core.widget.NestedScrollView(MobilePalette.scrollContext(requireContext())).apply { addView(list) }
            if(source!=null && (source.kind!=app.rawline.mobile.route.RouteSource.Kind.CLIENT || source.provider!=null)) body.addView(routeSourceNotice(source) { sheet.dismiss() },LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=dp(12) })
            val drag=MobileReorder(list,scroller,{},{ ids ->
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    // Profiles the sheet does not show keep their places.
                    val moved=ids.iterator()
                    RouteManager.saveOrder(RouteManager.all().map { if(it.id in ids && moved.hasNext()) moved.next() else it.id })
                }
            })
            routes.forEachIndexed { index,route ->
                val row=LinearLayout(requireContext()).apply {
                    // One line each, the current one lit: a caption under it only made that row taller than the rest.
                    orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(52);setPadding(dp(16),dp(6),dp(16),dp(6))
                    // While the provider's routing decides, no client profile is shown as the current one.
                    background=tile(!locked && route.id==DataStore.currentRouteId);isFocusable=true
                    contentDescription=route.name+if(!locked && route.id==DataStore.currentRouteId) ", "+getString(R.string.route_profile_current) else ""
                    addView(text(route.name,15f).apply { setTypeface(typeface,Typeface.BOLD);maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END;setPadding(0,0,0,0) })
                    setOnClickListener { sheet.dismiss();useClientRoute(route.id,route.name,locked) }
                    MobileFeedback.apply(this)
                }
                drag.bind(row,row,route.id)
                list.addView(row,LinearLayout.LayoutParams(-1,-2).apply { if(index>0) topMargin=dp(6) })
            }
            body.addView(scroller,LinearLayout.LayoutParams(-1,-2,1f))
            body.addView(LinearLayout(requireContext()).apply {
                isBaselineAligned=false
                fun action(label: String, callback: (View) -> Unit)=text(label,14f).apply {
                    gravity=Gravity.CENTER;minHeight=dp(52);setPadding(dp(10),dp(8),dp(10),dp(8));background=tile();isFocusable=true
                    setOnClickListener(callback);MobileFeedback.apply(this)
                }
                addView(action(getString(R.string.qmobile_route_profile_add)) {
                    sheet.dismiss();startActivity(Intent(requireContext(),app.rawline.mobile.ui.route.RouteProfileActivity::class.java))
                },LinearLayout.LayoutParams(0,-1,1f).apply { marginEnd=dp(6) })
                addView(action(getString(R.string.qmobile_route_manage)) { sheet.dismiss();host().displayFragmentWithId(R.id.nav_route) },LinearLayout.LayoutParams(0,-1,1f).apply { marginStart=dp(6) })
            },LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(12) })
            sheet.setContentView(body)
            sheet.show()
        }
    }
    /** Live speed in the closed sheet, like the classic notification shows it. */
    fun updateSpeed(down: Long, up: Long) {
        if(!isAdded) return
        lastDown=down;lastUp=up
        sheetSpeed?.visibility=View.VISIBLE
        sheetDown?.text="↓ "+rateText(down)
        sheetUp?.text="↑ "+rateText(up)
    }
    private fun powerCovered(): Boolean {
        return power?.hasWindowFocus()==false ||
            android.os.SystemClock.uptimeMillis()-MobileSheetDialog.closedAt<350
    }
    private fun host() = requireActivity() as MainActivity
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        readPalette()
        val scroll = FrameLayout(requireContext()).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            background = MobileHomeBackdrop()
        }
        content = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(20))
        }
        scroll.addView(content, FrameLayout.LayoutParams(-1,-1))
        scroll.setOnDragListener { _,event ->
            val state=event.localState as? MobileReorder ?: return@setOnDragListener false
            when(event.action) {
                DragEvent.ACTION_DRAG_STARTED -> if(state.movable) {
                    activeProfileDrag=state
                    revealGroupTabs(true)
                    groupDragPreview.start(renderedGroupId,serverScrollView?.scrollY ?: 0)
                }
                DragEvent.ACTION_DRAG_ENDED -> {
                    revealGroupTabs(false)
                    stopGroupScroll()
                    state.endDrag(event.result)
                }
            }
            true
        }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        return scroll
    }
    override fun onViewCreated(view: View, state: Bundle?) {
        super.onViewCreated(view, state)
        androidx.core.content.ContextCompat.registerReceiver(requireContext(),nativeStatusReceiver,
            android.content.IntentFilter(app.rawline.mobile.bg.carrier.NativeConnectionStatus.action()),requireContext().packageName+".SERVICE",null,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        nativeReceiverRegistered=true
        // The screen appears whole, not piece by piece: nothing is drawn before its first render, for a second at most.
        val shownAt=android.os.SystemClock.uptimeMillis()
        view.viewTreeObserver.addOnPreDrawListener(object: android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if(renderedStructure==null && !isHidden && android.os.SystemClock.uptimeMillis()-shownAt<1000) return false
                view.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        })
        readNativeStatus()
        state?.getLongArray("knownGroups")?.let { knownGroups.addAll(it.toList()) }
        state?.let { saved -> saved.getLongArray("pageGroups")?.zip(saved.getIntArray("profilePages")?.toList().orEmpty())?.let { profilePages.putAll(it) } }
        state?.let { saved -> saved.getLongArray("scrollGroups")?.zip(saved.getIntArray("groupScrollPositions")?.toList().orEmpty())?.let { groupScrollPositions.putAll(it) } }
        observer = object : InvalidationTracker.Observer("groups", "profiles") {
            override fun onInvalidated(tables: Set<String>) = scheduleRefresh()
        }.also { SagerDatabase.instance.invalidationTracker.addObserver(it) }
        GroupRepo.addListener(groupListener)
        viewLifecycleOwner.lifecycleScope.launch { SubscriptionClient.states.collect { updateSubscriptionButtons() } }
        viewLifecycleOwner.lifecycleScope.launch { app.rawline.mobile.route.ProviderGeoAssets.states.collect { updateGeoStatus() } }
        viewLifecycleOwner.lifecycleScope.launch { UpdateDiscovery.available.collect { updateUpdatesBadge() } }
        viewLifecycleOwner.lifecycleScope.launch { TestSessionClient.queuedProfiles.collect { updateLatencies() } }
        viewLifecycleOwner.lifecycleScope.launch { TestSessionClient.state.collect {
            updateLatencies()
            if(currentTestArmed && DataStore.serviceState.connected && it.testCurrent && !it.running) {
                val ping=it.rows.values.firstOrNull { row -> row.ok && row.latency>0 }?.latency
                // The number stays with its unit when the line wraps.
                currentPing=if(ping!=null && !it.cancelled) getString(R.string.qmobile_ping_success,ping).let { text -> text.substringBeforeLast(' ')+'\u00A0'+text.substringAfterLast(' ') } else getString(R.string.qmobile_unavailable)
                currentCheck?.text=currentPing
                currentTestArmed=false
                updateState()
                currentResultJob?.cancel()
                currentResultJob=viewLifecycleOwner.lifecycleScope.launch {
                    kotlinx.coroutines.delay(2500)
                    currentPing=null
                    currentCheck?.text=getString(R.string.qmobile_check_connection)
                }
            }
        } }
        viewLifecycleOwner.lifecycleScope.launch {
            while(true) { updateState(); kotlinx.coroutines.delay(1000) }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLongArray("knownGroups", knownGroups.toLongArray())
        outState.putLongArray("pageGroups", profilePages.keys.toLongArray())
        outState.putIntArray("profilePages", profilePages.values.toIntArray())
        outState.putLongArray("scrollGroups",groupScrollPositions.keys.toLongArray())
        outState.putIntArray("groupScrollPositions",groupScrollPositions.values.toIntArray())
        super.onSaveInstanceState(outState)
    }
    private var focusConnectOnRender = true
    override fun onResume() { super.onResume(); focusConnectOnRender = true; refresh(); readNativeStatus() }
    override fun onPause() {
        activeProfileDrag?.cancel()
        groupReorder?.cancel();profileReorders.values.forEach { it.cancel() }
        load?.cancel()
        power?.scaleX=1f; power?.scaleY=1f
        super.onPause()
    }
    /** Broadcasts only carry changes, so a screen made anew starts from what the service last wrote down. */
    private fun readNativeStatus() {
        viewLifecycleOwner.lifecycleScope.launch {
            val snapshots=withContext(Dispatchers.IO) { app.rawline.mobile.bg.carrier.NativeConnectionStatus.read() to app.rawline.mobile.bg.carrier.NativeConnectionStatus.read(true) }
            nativeConnection=snapshots.first;nativeTest=snapshots.second;updateState()
        }
    }
    override fun onDestroyView() {
        groupPickerSheet?.dismiss()
        groupPickerSheet = null
        activeProfileDrag?.cancel()
        if(nativeReceiverRegistered) { requireContext().unregisterReceiver(nativeStatusReceiver);nativeReceiverRegistered=false }
        groupReorder?.cancel();groupReorder=null;profileReorders.values.forEach { it.cancel() };profileReorders.clear();reordering=false
        groupChip = null; groupTabs = null; sheetDown = null; sheetUp = null
        geoBanner = null; updatesTile = null; geoStatus = null; geoProgress = null; geoCheck = null
        GroupRepo.removeListener(groupListener)
        observer?.let { SagerDatabase.instance.invalidationTracker.removeObserver(it) }
        observer = null; load?.cancel(); content = null; power = null
        currentResultJob?.cancel(); currentResultJob=null
        if(!currentTestArmed) currentPing=null
        openSwipe=null; renderedStructure=null
        stopGroupScroll()
        serverScrollView=null; serverRows=null; chromeKey=null; subscriptionTop=null
        serverHeader=null; groupHeads.clear()
        groupStrip?.removeCallbacks(previewHoveredGroup)
        groupStrip=null;groupStripScroll=null;groupLeftIndicator=null;groupRightIndicator=null;serverDropArea=null;renderedGroupId=0L
        serverScrollRestorePending = false
        pendingMovedProfile=null;renderedGroupOrder=emptyList()
        groupViews.clear(); refreshButtons.clear(); latencyViews.clear(); profileRows.clear()
        super.onDestroyView()
    }
    private val profileRows=mutableMapOf<Long,View>()
    private var renderedStructure: List<GroupContent>? = null
    /** Set when another subscription is chosen: the rows still being added to this one are no longer needed. */
    private var chosenGroup: Long? = null
    private var pinnedProfileIds=emptySet<Long>()
    private fun ViewGroup.childrenList(): List<View> = (0 until childCount).map { getChildAt(it) }
    fun refresh() {
        val previewGroup=groupDragPreview.previewGroupId
        if (content == null || !isAdded || !isResumed || isHidden || profileTransferPending ||
            (reordering && (previewGroup==null || previewGroup==renderedGroupId))) return
        if(load?.isActive==true) { refreshPending=true;return }
        refreshPending=false
        chosenGroup=null
        readPalette()
        val colors=listOf(surface,blue,foregroundColor,muted,toolbarColor,backgroundColor)
        val pageSnapshot=profilePages.toMap()
        val previousStructure=renderedStructure
        load = viewLifecycleOwner.lifecycleScope.launch {
            var completed=false
            val nextLatencyViews=latencyViews.toMutableMap()
            val nextProfileRows=profileRows.toMutableMap()
            val nextGroupViews=groupViews.toMutableMap()
            val nextRefreshButtons=refreshButtons.toMutableMap()
            val nextProfileReorders=profileReorders.toMutableMap()
            try {
            val selected=withContext(Dispatchers.IO) { DataStore.selectedProxy }
            val focusedGroup=withContext(Dispatchers.IO) { previewGroup ?: GroupRepo.currentId() }
            val (groups,structure,pageOfFocused)=withContext(Dispatchers.IO) {
                val pinned=pinnedGroups()
                val pinnedServers=pinnedProfiles().also { pinnedProfileIds=it }
                val groups=GroupRepo.all().sortedBy { if(it.id in pinned) 0 else 1 }.map {
                    // Pinned servers lead their group; the rest keep the group's order.
                    it to if(it.id==focusedGroup) SagerDatabase.proxyDao.getIdsByGroup(it.id).sortedBy { id -> if(id in pinnedServers) 0 else 1 } else emptyList()
                }
                val focusedIds=groups.firstOrNull { it.first.id==focusedGroup }?.second.orEmpty()
                val window=MobileProfilePaging.window(focusedIds,pageSnapshot[focusedGroup],selected)
                // Only the page is read whole, however many servers the subscription has.
                val pageIds=focusedIds.subList(window.start,window.end)
                val pageRows=SagerDatabase.proxyDao.getEntitiesSafe(pageIds).associateBy { it.id }
                val shown=pageIds.mapNotNull { pageRows[it] }
                val keys=groups.map { (group,ids) ->
                    val focused=group.id==focusedGroup
                    GroupContent(group.copy(subOptions=group.subOptions.copy()),ids,if(focused) shown.map { ProfileContent(it.id,it.type,it.name,it.outboundJson) } else emptyList(),false,if(focused) window.page else 0,colors,
                        // Only the cards on the screen carry the line: grouped, that is the focused subscription alone.
                        if(focused) routeLabel(group,pageRows[selected] ?: (if(selected in ids) selected else ids.firstOrNull())?.let { SagerDatabase.proxyDao.getByIdSafe(it) }) else "",
                        if(focused) shown.filter { app.rawline.mobile.ui.warp.WarpMark.shown(it,group) }.mapTo(HashSet()) { it.id } else emptySet(),
                        focused && app.rawline.mobile.ui.warp.WarpProfiles.connectionUsesWarp(group))
                }
                // Parse the first rows off the UI thread; the others are parsed as they are added.
                if(previousStructure != keys) shown.take(FIRST_ROWS).forEach { it.displayName();it.displaySubtitle() }
                Triple(groups,keys,window to shown)
            }
            val (window,shownProfiles)=pageOfFocused
            if((reordering && previewGroup==null) || (previewGroup!=null && previewGroup!=groupDragPreview.previewGroupId)) return@launch
            val column = content ?: return@launch
            groups.forEach { (group, _) -> knownGroups.add(group.id) }
            val landscape=resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE
            val groupHeaderJoined = MobileHomeLayout.groupHeaderJoined(landscape)
            val tilesBottom=tilesAtBottom()
            val tilesNear = MobileHomeLayout.tilesNearList && tilesBottom == (controlAtBottom() && !landscape)
            val tilesKey="${extendedTiles()}:$tilesBottom:$tilesNear:${homeSwitchesOn()}:${controlAtBottom()}:${chipAtBottom()}:${chipNearList()}:"+
                "${MobileHomeLayout.scrollParts}:${MobileHomeLayout.compactControl}:${MobileHomeLayout.compactTiles}:${MobileHomeLayout.hiddenSwitch}:${MobileHomeLayout.proxySwitchFirst}:${MobileHomeLayout.hiddenTiles}:${MobileHomeLayout.chipHidden}:$groupHeaderJoined"
            // A moved tile bar rebuilds the screen even when the server list is the same.
            val unchanged=withContext(Dispatchers.Default) { previousStructure == structure } && renderedGroupId==focusedGroup && chromeKey?.endsWith(":$tilesKey")!=false
            if (unchanged) {
                shownProfiles.forEach { nextLatencyViews[it.id]?.tag = it.latency }
                updateLatencies()
                updateState()
                completed=true
                return@launch
            }
            // Both styles and both list modes: nothing to show is the lone server list with nothing in it.
            val hasServers = groups.size>1 || groups.any { it.second.isNotEmpty() || it.first.isSubscription }
            val hwid = app.rawline.mobile.group.RequestIdentity.applyCustomHwidParams(app.rawline.mobile.group.DeviceDetails.get(),DataStore.subCustomHwidParams).hwid
            val nextChromeKey="$surface:$blue:$hasServers:$hwid:$tilesKey"
            val previousScroll = serverScrollView
            val previousGroup = renderedGroupId
            val previousPosition = previousScroll?.scrollY
            if(chromeKey != nextChromeKey) {
                chromeKey=nextChromeKey
                groupReorder=null;nextProfileReorders.clear()
                groupStrip=null;groupStripScroll=null;groupLeftIndicator=null;groupRightIndicator=null;serverDropArea=null
                column.removeAllViews(); nextLatencyViews.clear(); nextProfileRows.clear(); nextGroupViews.clear(); nextRefreshButtons.clear()
                // Landscape: the header and the power button in a side column, so the server list keeps the full height.
                column.orientation=if(landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                val side0=if(landscape) LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL } else column
                val body=if(landscape) LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL } else column
                val side=side0
                sheetSpeed=null
                if(landscape) {
                    column.addView(ScrollView(requireContext()).apply { isVerticalScrollBarEnabled=false;addView(side,FrameLayout.LayoutParams(-1,-2)) },LinearLayout.LayoutParams(dp(280),-1))
                    column.addView(body,LinearLayout.LayoutParams(0,-1,1f).apply { marginStart=dp(12) })
                }
                openSwipe=null
                val header = LinearLayout(requireContext()).apply { gravity = Gravity.CENTER_VERTICAL; setTag(R.id.home_part,"tiles") }
                fun headerIcon(icon: Int, description: String, callback: (View) -> Unit) = ImageButton(requireContext()).apply {
                    setImageResource(icon); imageTintList=android.content.res.ColorStateList.valueOf(foregroundColor); background = tile(); (if(MobileHomeLayout.compactTiles) dp(10) else dp(12)).let { setPadding(it,it,it,it) }
                    contentDescription = description; setOnClickListener { callback(it) }; MobileFeedback.apply(this)
                }
                val extended=extendedTiles()
                updatesTile=null;homeTitle=null;modeSwitches=emptyMap();groupChip=null
                val settingsTile=headerIcon(R.drawable.ic_mobile_settings, getString(R.string.qmobile_settings)) { host().displayFragmentWithId(R.id.nav_settings) }
                val addTile=headerIcon(R.drawable.ic_mobile_add, getString(R.string.qmobile_add)) { addMenu(it) }
                val hiddenTiles=MobileHomeLayout.hiddenTiles
                val quick = if(extended) listOfNotNull(
                    if("mode" in hiddenTiles) null else headerIcon(R.drawable.ic_mobile_tun, getString(R.string.service_mode)) { modeMenu(it) },
                    if("route" in hiddenTiles) null else headerIcon(R.drawable.ic_mobile_route, getString(R.string.route_profile_quick_switch)) { routingMenu(it) },
                    if("groups" in hiddenTiles) null else headerIcon(R.drawable.ic_mobile_subscriptions, getString(R.string.qmobile_manage_groups)) { subscriptionsMenu(it) },
                    if("updates" in hiddenTiles) null else headerIcon(R.drawable.ic_mobile_update, getString(R.string.qmobile_updates)) { updatesMenu(it) }.also { updatesTile=it;updateUpdatesBadge() },
                ) else emptyList()
                // The new style has no tile bar: a corner menu reaches the same four menus, adding sits with the subscriptions.
                val quickMenu=if(!extended) headerIcon(R.drawable.ic_mobile_more, getString(R.string.qmobile_quick_menu)) { anchor ->
                    val popup=androidx.appcompat.widget.PopupMenu(requireContext(),anchor)
                    popup.menu.add(R.string.service_mode).setOnMenuItemClickListener { modeMenu(anchor); true }
                    popup.menu.add(R.string.route_profile_quick_switch).setOnMenuItemClickListener { routingMenu(anchor); true }
                    // The menu has a width limit: the long label was cut short.
                    popup.menu.add(R.string.qmobile_groups_menu).setOnMenuItemClickListener { subscriptionsMenu(anchor); true }
                    // The same dot the corner button shows, on the item it is about.
                    val updates=getString(R.string.qmobile_updates)
                    val title=if(DataStore.updateCheckAuto && UpdateDiscovery.available.value!=null) android.text.SpannableString("$updates  ●").apply {
                        setSpan(android.text.style.ForegroundColorSpan(MobilePalette.accent(requireContext())),updates.length+2,length,0)
                    } else updates
                    popup.menu.add(title).setOnMenuItemClickListener { updatesMenu(anchor); true }
                    popup.show()
                }.also { updatesTile=it;updateUpdatesBadge() } else null
                val tiles = if(quickMenu!=null) listOf(quickMenu, settingsTile) else if(extended) listOf(settingsTile) + quick else listOf(settingsTile, addTile)
                tiles.forEachIndexed { index, button ->
                    header.addView(button, LinearLayout.LayoutParams(0, dp(MobileHomeLayout.tileSize()), 1f).apply {
                        if (index < tiles.lastIndex && extended) marginEnd = dp(8)
                    })
                    // Standard: the two tiles sit in the corners.
                    if (!extended && index == 0) header.addView(FrameLayout(requireContext()).apply {
                        homeTitle=text(getString(R.string.app_name),18f).apply { setTypeface(typeface,Typeface.BOLD); gravity=Gravity.CENTER; setPadding(0,0,0,0); maxLines=1 }
                        addView(homeTitle,FrameLayout.LayoutParams(-2,-2,Gravity.CENTER))
                    }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(6); marginEnd = dp(6) })
                }
                header.gravity = Gravity.CENTER
                header.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                    if (right - left != oldRight - oldLeft) {
                        val full = dp(MobileHomeLayout.tileSize())
                        val size = minOf(full, ((right - left - dp(8) * (tiles.size - 1)) / tiles.size).coerceAtLeast(1))
                        // The tile bar spans the row whatever tiles were taken away; the standard pair stays square in the corners.
                        val stretch = extended && size == full
                        tiles.forEach { button ->
                            button.layoutParams = (button.layoutParams as LinearLayout.LayoutParams).apply {
                                width = if (stretch) 0 else size; height = size; weight = if (stretch) 1f else 0f
                            }
                        }
                    }
                }
                if(!tilesBottom && !tilesNear) side.addView(header, LinearLayout.LayoutParams(-1, -2))
                // The subscription in use, as one card with a list behind it, and adding beside it.
                val chipBottom=chipAtBottom() && !landscape
                if(MobileHomeLayout.chipHidden) groupChip=null
                val chipRow=if(MobileHomeLayout.chipHidden) null else LinearLayout(requireContext()).apply {
                    gravity=Gravity.CENTER_VERTICAL;setTag(R.id.home_part,"chip")
                    groupChip=text("",16f).apply {
                        setTypeface(typeface,Typeface.BOLD);maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END;gravity=Gravity.CENTER_VERTICAL
                        setPadding(dp(16),0,dp(12),0);background=tile();isFocusable=true
                        val arrow=androidx.core.content.ContextCompat.getDrawable(requireContext(),R.drawable.ic_mobile_chevron)?.mutate()
                        arrow?.setBounds(0,0,dp(22),dp(22))
                        setCompoundDrawablesRelative(null,null,android.graphics.drawable.RotateDrawable().apply { drawable=arrow;fromDegrees=90f;toDegrees=90f;level=1;setBounds(0,0,dp(22),dp(22)) },null)
                        setOnClickListener { groupPicker() };MobileFeedback.apply(this)
                    }
                    addView(groupChip,LinearLayout.LayoutParams(0,dp(48),1f).apply { marginEnd=dp(8) })
                    addView(addTile,LinearLayout.LayoutParams(dp(48),dp(48)))
                }
                val chipNear=chipNearList()
                if(!chipBottom && !chipNear) chipRow?.let { side.addView(it,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(14) }) }
                val centre = FrameLayout(requireContext()).apply { setTag(R.id.home_part,"control") }
                var statusRow: LinearLayout?=null
                val dockBottom=controlAtBottom() && !landscape
                val controlParent=if(dockBottom) LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL } else side
                var dockLeft: FrameLayout?=null
                if(homeSwitchesOn()) {
                    val rows=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL;setTag(R.id.home_part,"control") }
                    // Side by side in one row: the server list keeps the room the button took.
                    val pair=LinearLayout(requireContext()).apply { isBaselineAligned=false;if(landscape) orientation=LinearLayout.VERTICAL }
                    val hiddenSwitch=MobileHomeLayout.hiddenSwitch
                    val switchHeight=dp(if(MobileHomeLayout.compactControl) 44 else 52)
                    val orderedSwitches = MobileHomeLayout.modeSwitches()
                    val switches=orderedSwitches.filter { it.first!=hiddenSwitch }.mapIndexed { index,(mode,label) ->
                        // The switch only shows the state of the service, so a declined VPN request leaves it off.
                        val switch=androidx.appcompat.widget.SwitchCompat(requireContext()).apply {
                            isClickable=false;isFocusable=false
                            jumpDrawablesToCurrentState()
                        }
                        pair.addView(LinearLayout(requireContext()).apply {
                            gravity=Gravity.CENTER_VERTICAL;minimumHeight=switchHeight;setPadding(dp(14),dp(2),dp(8),dp(2));background=tile();isFocusable=true
                            addView(text(getString(label),14f).apply { setPadding(0,dp(4),dp(6),dp(4)) },LinearLayout.LayoutParams(0,-2,1f))
                            addView(switch)
                            setOnClickListener { pickMode(mode) }
                            MobileFeedback.apply(this)
                        },(if(landscape) LinearLayout.LayoutParams(-1,-2).apply { if(index>0) topMargin=dp(6) } else LinearLayout.LayoutParams(0,-1,1f).apply { if(index>0) marginStart=dp(8) }))
                        mode to switch
                    }
                    rows.addView(pair,LinearLayout.LayoutParams(-1,-2))
                    modeSwitches=switches.toMap()
                    // The state, the subscription and the server, a line each in one size (updateState trims each line).
                    power=text("",12f,muted).apply { gravity=Gravity.CENTER;maxLines=3;includeFontPadding=false }
                    power?.setOnClickListener { openConnections() }
                    if(switches.size==1) {
                        // The removed switch's half shows the state and the server in use, so no gap is left.
                        power?.let { cell ->
                            cell.tag=SWITCH_CELL;cell.gravity=Gravity.START or Gravity.CENTER_VERTICAL;cell.setPadding(dp(10),dp(2),dp(6),dp(2));cell.minimumHeight=switchHeight
                            cell.maxLines=4;cell.ellipsize=android.text.TextUtils.TruncateAt.END
                            // Free room, not a button: the text sits on the screen beside the remaining switch.
                            cell.background=null
                            val slot = orderedSwitches.indexOfFirst { it.first == hiddenSwitch }
                            if (slot == 0) (pair.getChildAt(0).layoutParams as LinearLayout.LayoutParams).apply {
                                if (landscape) topMargin = dp(6) else marginStart = dp(8)
                            }
                            pair.addView(cell, slot, if(landscape) LinearLayout.LayoutParams(-1,-2).apply { if(slot>0) topMargin=dp(6) } else LinearLayout.LayoutParams(0,-1,1f).apply { if(slot>0) marginStart=dp(8) })
                        }
                    }
                    // Docked at the bottom, the state and the server in use sit above the switches, read first.
                    else if(dockBottom) rows.addView(power,0,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=dp(6) })
                    else rows.addView(power,LinearLayout.LayoutParams(-1,-2))
                    controlParent.addView(rows,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(if(dockBottom) 2 else 10) })
                } else {
                power = action("") { if(!powerCovered()) { host().toggleService() } }.apply {
                    contentDescription = getString(R.string.qmobile_connect)
                    background = MobileOrbArtwork(requireContext(), getString(R.string.qmobile_orb_idle), MobileHomeLayout.compactControl)
                    // A remote or keyboard has no ripple to show where it stands.
                    setOnFocusChangeListener { button,focused -> (button.background as? MobilePowerArtwork)?.focused=focused }
                    var pressAnimator: android.animation.ValueAnimator? = null
                    var serverTouch = false
                    setOnTouchListener { _, event ->
                        val orb = background as? MobileOrbArtwork
                        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN)
                            serverTouch = orb?.hitsServer(event.x, event.y) == true
                        if (serverTouch) {
                            if (event.actionMasked == android.view.MotionEvent.ACTION_UP && orb?.hitsServer(event.x, event.y) == true)
                                openConnections()
                            if (event.actionMasked == android.view.MotionEvent.ACTION_UP ||
                                event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) serverTouch = false
                            return@setOnTouchListener true
                        }
                        // The new button spans its row for the line under it: only a touch on the disc presses it.
                        if(event.actionMasked==android.view.MotionEvent.ACTION_DOWN) {
                            val disc=dp(MobileHomeLayout.orbSize(true))
                            val reach=MobileOrbArtwork.radius(disc)*1.35f
                            val dx=event.x-width/2f; val dy=event.y-MobileOrbArtwork.centerY(disc)
                            if(dx*dx+dy*dy>reach*reach) return@setOnTouchListener true
                        }
                        val artwork=background as? MobilePowerArtwork
                        val target=when(event.actionMasked) {
                            android.view.MotionEvent.ACTION_DOWN -> .92f
                            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> 1f
                            else -> null
                        }
                        if(artwork!=null && target!=null) {
                            pressAnimator?.cancel()
                            pressAnimator=android.animation.ValueAnimator.ofFloat(artwork.pressScale,target).apply {
                                duration=if(target<1f) 90 else 150
                                interpolator=android.view.animation.DecelerateInterpolator()
                                addUpdateListener { artwork.pressScale=it.animatedValue as Float }
                                start()
                            }
                        }
                        false
                    }
                }
                run {
                    // A smaller button right under the subscription: the servers and the subscription's actions keep the screen.
                    // The view spans the row and is 16 dp taller than the disc: the subscription and server line has the width.
                    val orb=MobileHomeLayout.orbSize(true)
                    val button = power
                    val artwork=button?.background as? MobileOrbArtwork
                    artwork?.discSize=dp(orb)
                    centre.addView(button, FrameLayout.LayoutParams(-1, dp(orb+16), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
                    if(dockBottom) {
                        centre.background=MobileDockGlass(MobilePalette.cardDp*resources.displayMetrics.density,MobileOrbArtwork.centerY(dp(orb)),MobileOrbArtwork.radius(dp(orb))*1.26f,dp(104*orb/190).toFloat())
                        // The check and the speed hold the dock's lower corners: the line keeps between them.
                        button?.addOnLayoutChangeListener { view,_,_,_,_,_,_,_,_ -> artwork?.textRoom=(view.width-2*dp(14+92+6)).toFloat() }
                    }
                    controlParent.addView(centre, LinearLayout.LayoutParams(-1, dp(if(dockBottom) orb+20 else orb+16)).apply { topMargin=dp(4) })
                    // The subscription and the server on two lines when one is too narrow for them: the button grows by that line.
                    artwork?.linesChanged={ lines -> centre.post {
                        if (button == null || button !== power || !centre.isAttachedToWindow) return@post
                        val extra=if(lines==2) dp(16) else 0
                        button.layoutParams=button.layoutParams.apply { height=dp(orb+16)+extra }
                        centre.layoutParams=centre.layoutParams.apply { height=dp(if(dockBottom) orb+20 else orb+16)+extra }
                    } }
                }
                }
                run {
                    sheetDown=text("↓ "+rateText(lastDown),12f,muted).apply { setPadding(dp(6),dp(2),dp(6),dp(2));maxLines=1 }
                    sheetUp=text("↑ "+rateText(lastUp),12f,muted).apply { setPadding(dp(6),dp(2),dp(6),dp(2));maxLines=1 }
                    // A fixed height: one line or two beside the speed, the list under it stays put.
                    if(dockBottom && !homeSwitchesOn()) {
                        // Either side of the caption in the panel, the same distance from its edges.
                        dockLeft=FrameLayout(requireContext())
                        centre.addView(dockLeft,FrameLayout.LayoutParams(dp(92),-2,Gravity.START or Gravity.BOTTOM).apply { marginStart=dp(14);bottomMargin=dp(14) })
                        val speed=LinearLayout(requireContext()).apply {
                            orientation=LinearLayout.VERTICAL
                            for(label in listOf(sheetDown,sheetUp)) { label?.gravity=Gravity.END or Gravity.CENTER_VERTICAL;addView(label,LinearLayout.LayoutParams(-1,dp(22))) }
                        }
                        sheetSpeed=speed
                        centre.addView(speed,FrameLayout.LayoutParams(dp(92),-2,Gravity.END or Gravity.BOTTOM).apply { marginEnd=dp(14);bottomMargin=dp(14) })
                    } else {
                    // Speed changes every second: in fixed boxes that repaints two labels, not the layout of the whole screen.
                    statusRow=LinearLayout(requireContext()).apply {
                        gravity=Gravity.CENTER_VERTICAL;setPadding(dp(10),0,dp(6),0);setTag(R.id.home_part,"control")
                        for(label in listOf(sheetDown,sheetUp)) { label?.gravity=Gravity.END or Gravity.CENTER_VERTICAL;addView(label,LinearLayout.LayoutParams(dp(84),dp(24))) }
                    }
                    sheetSpeed=statusRow
                    // At the bottom the check and speed stay above the switches, next to the list.
                    // Two lines of the check fit; no taller, so no empty band under it.
                    if(dockBottom) controlParent.addView(statusRow,0,LinearLayout.LayoutParams(-1,dp(34)))
                    else side.addView(statusRow,LinearLayout.LayoutParams(-1,dp(34)))
                    }
                }
                updateState()
                val imports = LinearLayout(requireContext())
                fun importButton(label: String, icon: Int, callback: () -> Unit) = LinearLayout(requireContext()).apply {
                    gravity=Gravity.CENTER; isFocusable=true; contentDescription=label
                    setOnClickListener { callback() }
                    background=tile()
                    addView(ImageView(requireContext()).apply { setImageResource(icon); imageTintList=android.content.res.ColorStateList.valueOf(foregroundColor); importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(24),dp(24)).apply { marginEnd=dp(10) })
                    addView(text(label,14f).apply { setPadding(0,0,0,0); importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO })
                }
                imports.addView(importButton(getString(R.string.qmobile_clipboard), R.drawable.ic_mobile_clipboard) { importClipboard() }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
                imports.addView(importButton(getString(R.string.qmobile_qr), R.drawable.ic_mobile_qr) { startActivity(Intent(requireContext(), ScannerActivity::class.java)) }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(8) })
                if (hasServers) {
                    val above=FrameLayout(requireContext())
                    currentCheck=text(currentPing ?: getString(R.string.qmobile_check_connection),12f,muted).apply {
                        id = R.id.current_connection_check
                        // Text taller than its box gets a scroll bar on some phones, so it always fits.
                        setLines(2);includeFontPadding=false;setPadding(dp(2),0,dp(2),0);gravity=Gravity.BOTTOM
                        isFocusable=true
                        tag=MobileFeedback.NONE
                        setOnClickListener { checkCurrentConnection() }
                    }
                    above.addView(currentCheck,FrameLayout.LayoutParams(-2,-2,Gravity.START or Gravity.CENTER_VERTICAL))
                    subscriptionTop=above
                    above.layoutParams=LinearLayout.LayoutParams(-1,dp(64))
                    updateState()
                } else { currentCheck=null;subscriptionTop=null }
                geoBanner = LinearLayout(requireContext()).apply {
                    gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12),dp(8),dp(12),dp(8)); minimumHeight = dp(48)
                    background = tile()
                    visibility = View.GONE
                    // A tap hides the card; a new download shows it again.
                    contentDescription = getString(R.string.update_action_hide)
                    setOnClickListener { app.rawline.mobile.route.ProviderGeoAssets.dismiss() }
                }
                geoStatus = text("",14f).apply { setPadding(0,0,dp(12),0) }
                geoProgress = ProgressBar(requireContext()).apply { isIndeterminate = true; indeterminateTintList = android.content.res.ColorStateList.valueOf(blue); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
                geoCheck = ImageView(requireContext()).apply { setImageResource(R.drawable.ic_baseline_check_circle_24); imageTintList = android.content.res.ColorStateList.valueOf(Color.rgb(76,175,80)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
                geoBanner!!.addView(geoStatus,LinearLayout.LayoutParams(0,-2,1f))
                geoBanner!!.addView(geoProgress,LinearLayout.LayoutParams(dp(24),dp(24)))
                geoBanner!!.addView(geoCheck,LinearLayout.LayoutParams(dp(24),dp(24)))
                // Under the decoration, right above the subscriptions it is about.
                // In the new style the check sits beside the speed, under the button.
                subscriptionTop?.let { if(dockLeft!=null) { currentCheck?.setLines(3); currentCheck?.let { check -> fitWords(check,12f) }; it.layoutParams=FrameLayout.LayoutParams(-1,-2); dockLeft?.addView(it) } else if(statusRow!=null) {
                    // A narrow column (tablets, split screen) wraps the label onto a third line the row cuts off: it shrinks instead.
                    it.layoutParams=LinearLayout.LayoutParams(0,-1,1f); statusRow?.addView(it,0)
                    currentCheck?.let { check -> check.layoutParams=FrameLayout.LayoutParams(-1,-1); check.gravity=Gravity.START or Gravity.CENTER_VERTICAL; androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(check,8,12,1,android.util.TypedValue.COMPLEX_UNIT_SP) }
                } else body.addView(it) }
                if (!tilesBottom && tilesNear) side.addView(header, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
                if(!chipBottom && chipNear) chipRow?.let { side.addView(it,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(6);bottomMargin=dp(6) }) }
                updateGeoStatus()
                val serverPanel=LinearLayout(requireContext()).apply {
                    orientation=LinearLayout.VERTICAL;clipToOutline=true
                }
                run {
                    val area=FrameLayout(requireContext()).also { serverDropArea=it }
                    area.addView(serverPanel,FrameLayout.LayoutParams(-1,-2))
                    body.addView(area,LinearLayout.LayoutParams(-1,0,1f))
                    val tabs=LinearLayout(requireContext()).apply { gravity=Gravity.CENTER_VERTICAL;setPadding(0,dp(6),0,0) }
                    fun indicator(left: Boolean)=ImageView(requireContext()).apply {
                        setImageResource(R.drawable.ic_mobile_chevron)
                        imageTintList=android.content.res.ColorStateList.valueOf(blue)
                        rotation=if(left) 180f else 0f
                        scaleType=ImageView.ScaleType.CENTER_INSIDE
                        alpha=.35f
                        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    groupLeftIndicator=indicator(true)
                    groupRightIndicator=indicator(false)
                    val strip=LinearLayout(requireContext()).apply { orientation=LinearLayout.HORIZONTAL }
                    val stripScroll=HorizontalScrollView(requireContext()).apply {
                        isHorizontalScrollBarEnabled=false;isFillViewport=true
                        addView(strip,FrameLayout.LayoutParams(-2,-2))
                        val viewport=this
                        val taps=GestureDetector(context,object:GestureDetector.SimpleOnGestureListener() {
                            override fun onSingleTapUp(event:MotionEvent):Boolean {
                                if(reordering) return false
                                val x=viewport.scrollX+event.x
                                return strip.childrenList().firstOrNull { x>=it.left && x<it.right }?.performClick() ?: false
                            }
                        })
                        setOnTouchListener { _,event -> taps.onTouchEvent(event);false }
                        setOnScrollChangeListener { _,_,_,_,_ -> updateGroupIndicators() }
                        addOnLayoutChangeListener { _,left,_,right,_,oldLeft,_,oldRight,_ ->
                            if(right-left!=oldRight-oldLeft) sizeGroupTabs()
                            updateGroupIndicators()
                        }
                    }
                    groupStrip=strip;groupStripScroll=stripScroll
                    tabs.addView(groupLeftIndicator,LinearLayout.LayoutParams(dp(14),dp(20)))
                    tabs.addView(stripScroll,LinearLayout.LayoutParams(0,dp(54),1f))
                    tabs.addView(groupRightIndicator,LinearLayout.LayoutParams(dp(14),dp(20)))
                    // The new style opens these only while a server is being dragged to another subscription.
                    groupTabs=tabs
                    serverPanel.addView(tabs,LinearLayout.LayoutParams(-1,0))
                    serverPanel.addView(geoBanner,LinearLayout.LayoutParams(-1,-2).apply { setMargins(dp(5),dp(4),dp(5),0) })
                }
                val serverColumn=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL }
                val serverScroll=ScrollView(requireContext()).apply {
                    isVerticalScrollBarEnabled=false; isHorizontalScrollBarEnabled=false
                    clipToPadding=true
                    // Rows melt away at the edges of the list instead of being cut off.
                    isVerticalFadingEdgeEnabled=true;setFadingEdgeLength(dp(20))
                    addView(serverColumn,FrameLayout.LayoutParams(-1,-2))
                    setOnScrollChangeListener { scroll, _, y, _, _ ->
                        if (scroll === serverScrollView && !serverScrollRestorePending) groupScrollPositions[renderedGroupId]=y
                    }
                }
                serverHeader=FrameLayout(requireContext()).also { serverPanel.addView(it,LinearLayout.LayoutParams(-1,-2)) }
                serverPanel.addView(serverScroll,LinearLayout.LayoutParams(-1,-2))
                serverRows=serverColumn; serverScrollView=serverScroll
                if(!hasServers) {
                    body.addView(View(requireContext()), LinearLayout.LayoutParams(-1,0,1f))
                    val identity=LinearLayout(requireContext()).apply { gravity=Gravity.CENTER_VERTICAL or Gravity.CENTER_HORIZONTAL }
                    identity.addView(text("HWID: $hwid",14f,muted).apply { setPadding(dp(4),dp(4),dp(4),dp(4));maxLines=1;maxWidth=(resources.displayMetrics.widthPixels-dp(96)).coerceAtLeast(dp(120));ellipsize=android.text.TextUtils.TruncateAt.MIDDLE;contentDescription="HWID: $hwid" },LinearLayout.LayoutParams(-2,-2))
                    identity.addView(iconAction(R.drawable.ic_mobile_copy_outline,ru("Скопировать HWID")) { SagerNet.trySetPrimaryClip(hwid) }.apply {
                        imageTintList=android.content.res.ColorStateList.valueOf(blue)
                        setPadding(dp(13),dp(13),dp(13),dp(13))
                    },LinearLayout.LayoutParams(dp(40),dp(40)))
                    body.addView(identity,LinearLayout.LayoutParams(-1,-2))
                    body.addView(text(getString(R.string.qmobile_empty),14f).apply { gravity=Gravity.CENTER; setPadding(dp(16),dp(16),dp(16),dp(12)) })
                    body.addView(imports,LinearLayout.LayoutParams(-1,dp(48)))
                }
                if(chipBottom && chipNear) chipRow?.let { body.addView(it,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(8) }) }
                if (tilesBottom && tilesNear) side.addView(header, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
                if(dockBottom) body.addView(controlParent,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(6) })
                if(chipBottom && !chipNear) chipRow?.let { body.addView(it,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(8) }) }
                // Appearance: the tile bar at the very bottom, under the server list.
                if(tilesBottom && !tilesNear) {
                    if(landscape) side.addView(View(requireContext()),LinearLayout.LayoutParams(-1,0,1f))
                    side.addView(header, LinearLayout.LayoutParams(-1, -2).apply { topMargin=dp(10) })
                }
                // With the switches the state line and the check-and-speed line are one row, without a second half-empty line:
                // the state and the server on the left, the check and the speed on the right.
                val status=statusRow
                val stateLine=power
                if(homeSwitchesOn() && status!=null && stateLine!=null && stateLine.tag!=SWITCH_CELL) {
                    (stateLine.parent as? ViewGroup)?.removeView(stateLine)
                    val check=status.childrenList().firstOrNull { it!==sheetDown && it!==sheetUp }
                    status.removeAllViews()
                    stateLine.tag=SWITCH_CELL;stateLine.gravity=Gravity.START or Gravity.CENTER_VERTICAL;stateLine.setPadding(0,0,dp(8),0)
                    status.addView(stateLine,LinearLayout.LayoutParams(0,-1,1f))
                    val speeds=LinearLayout(requireContext()).apply { gravity=Gravity.END;listOfNotNull(sheetDown,sheetUp).forEach { addView(it,LinearLayout.LayoutParams(dp(78),dp(20))) } }
                    status.addView(LinearLayout(requireContext()).apply {
                        orientation=LinearLayout.VERTICAL;gravity=Gravity.END or Gravity.CENTER_VERTICAL
                        check?.let { addView(it,LinearLayout.LayoutParams(dp(156),-2)); currentCheck?.gravity=Gravity.END or Gravity.CENTER_VERTICAL }
                        addView(speeds,LinearLayout.LayoutParams(-2,-2))
                    },LinearLayout.LayoutParams(-2,-1))
                    // updateState() may have hidden this row before it became the shared state container.
                    status.visibility=View.VISIBLE
                    // Only the speed hides while disconnected; the state stays readable.
                    sheetSpeed=speeds
                    // As tall as its three lines or the check over the speed, whichever is taller.
                    status.minimumHeight=dp(46);status.setPadding(status.paddingLeft,dp(4),status.paddingRight,dp(4))
                    status.layoutParams=status.layoutParams.apply { height=-2 }
                }
                // The parts chosen in the editor move from above the list into its own scroll, in their order; the others
                // stay on the screen. What belongs to no part (the check line, the geo notice) goes with the list.
                val listHolder=serverDropArea
                val listIndex=listHolder?.let { column.indexOfChild(it) } ?: -1
                val scrollParts=MobileHomeLayout.scrollParts
                if (groupHeaderJoined || (scrollParts.isNotEmpty() && !landscape && listIndex > 0)) {
                    val head=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL }
                    (0 until if (landscape) 0 else listIndex).map { column.getChildAt(it) }.filter { (it.getTag(R.id.home_part) as? String).let { part -> part==null || part in scrollParts } }.forEach { child ->
                        val params=child.layoutParams;column.removeView(child);head.addView(child,params)
                    }
                    val scrolled=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL }
                    // The subscription's heading keeps its own padding: no extra gap under the parts.
                    scrolled.addView(head,LinearLayout.LayoutParams(-1,-2))
                    // The subscription's own heading goes with it, above its servers.
                    if (groupHeaderJoined) serverHeader?.let { heading ->
                        (heading.parent as? ViewGroup)?.removeView(heading)
                        scrolled.addView(heading, LinearLayout.LayoutParams(-1, -2))
                    }
                    serverScroll.removeView(serverColumn)
                    scrolled.addView(serverColumn,LinearLayout.LayoutParams(-1,-2))
                    serverScroll.addView(scrolled,FrameLayout.LayoutParams(-1,-2))
                }
            }
            val serverColumn=serverRows ?: return@launch
            val serverScroll=serverScrollView ?: return@launch
            val groupDrag=groupReorder ?: MobileReorder(groupStrip!!,groupStripScroll!!,
                { reorderActive(it) },{ saveReorder(null,it) },
                { first,second -> (first in pinnedGroups())==(second in pinnedGroups()) },
                {},{}).also { groupReorder=it }
            val desired=mutableListOf<View>()
            val liveIds=groups.filter { it.first.id==focusedGroup }.flatMap { it.second }.toSet()
            nextLatencyViews.keys.retainAll(liveIds); nextProfileRows.keys.retainAll(liveIds)
            val liveGroups=groups.map { it.first.id }.toSet()
            nextGroupViews.keys.retainAll(liveGroups); nextRefreshButtons.keys.retainAll(liveGroups)
            nextProfileReorders.keys.retainAll(liveGroups)
            profilePages.keys.retainAll(liveGroups)
            groupScrollPositions.keys.retainAll(liveGroups)
            nextGroupViews.keys.retainAll(setOf(focusedGroup))
            nextProfileReorders.keys.retainAll(setOf(focusedGroup))

            var firstGroup = true
            var rest: (suspend () -> Boolean)? = null
            for ((groupIndex, pair) in groups.withIndex()) {
                val (group,ids)=pair
                if(group.id!=focusedGroup) continue
                val signature=structure[groupIndex]
                if(profilePages[group.id]==pageSnapshot[group.id]) profilePages[group.id]=window.page
                val visibleProfiles=if(signature.collapsed) emptyList() else shownProfiles
                val retainedEntry=nextGroupViews[group.id]
                val retained=if(withContext(Dispatchers.Default) { retainedEntry?.first==signature }) retainedEntry?.second else null
                if(retained != null) {
                    val retainedBox=retained as LinearLayout
                    val retainedRows=retainedBox.getChildAt(retainedBox.childCount-1) as LinearLayout
                    visibleProfiles.forEachIndexed { index,profile ->
                        val swipe=nextProfileRows[profile.id]?.parent as? MobileSwipeTile
                        if(swipe!=null && swipe.parent===retainedRows && retainedRows.getChildAt(index)!==swipe) {
                            retainedRows.removeView(swipe);retainedRows.addView(swipe,index)
                        }
                    }
                    desired.add(retained); firstGroup=false
                    visibleProfiles.forEach { nextLatencyViews[it.id]?.tag=it.latency }
                    continue
                }
                // A collapsed group or another page must release its old row references as well as its views.
                nextLatencyViews.clear();nextProfileRows.clear()
                var built=0
                val box = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
                // The full list keeps each group's header with its rows; one subscription at a time pins it.
                val head = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
                val rows =LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL }
                val profileDrag=MobileReorder(rows,serverScroll,{ reorderActive(it) },{
                    saveReorder(group.id,MobileProfilePaging.reorder(ids,visibleProfiles.take(built).map { p -> p.id },it))
                })
                profileDrag.movable=!group.isManaged
                val receiveProfile: (Long,Long?) -> Unit = { id,before ->
                    moveProfile(id,group.id,before ?: ids.getOrNull(window.end))
                }
                if(!group.isManaged) {
                    profileDrag.acceptFrom(box,positioned=true,receive=receiveProfile)
                    serverDropArea?.let {
                        profileDrag.acceptFrom(it,allowSameList=true,positioned=true,receive=receiveProfile)
                    }
                }
                nextProfileReorders[group.id]=profileDrag
                val title = LinearLayout(requireContext()).apply { gravity = Gravity.CENTER_VERTICAL }
                val arrow = ImageView(requireContext()).apply {
                    setImageResource(R.drawable.ic_mobile_chevron); imageTintList=android.content.res.ColorStateList.valueOf(muted); rotation=if(signature.collapsed) 0f else 90f
                    visibility=View.GONE
                }
                val heading = LinearLayout(requireContext()).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPaddingRelative(dp(12), 0, 0, 0)
                    minimumHeight = dp(48)
                    isFocusable = true
                }
                heading.addView(arrow,LinearLayout.LayoutParams(dp(20),dp(20)))
                val names=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL; setPaddingRelative(dp(10),dp(8),dp(4),dp(8)) }
                names.addView(text(group.displayName(), 17f).apply {
                    setPadding(0, 0, 0, 0)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    maxLines = 3
                    breakStrategy = android.text.Layout.BREAK_STRATEGY_SIMPLE
                })
                if(group.isSubscription && group.subLastUpdate>0) names.addView(text(java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT).format(java.util.Date(group.subLastUpdate*1000)),10f,muted).apply { setPadding(0,dp(3),0,0) })
                heading.addView(names,LinearLayout.LayoutParams(0,-2,1f))
                run {
                    val chipHidden = MobileHomeLayout.chipHidden
                    MobileSubscriptionSwipe.bind(
                        heading,
                        if (chipHidden) ::groupPicker else null,
                        { editGroup(group, true) },
                        if (chipHidden) null else ({ host().displayFragmentWithId(R.id.nav_group) }),
                    ) { direction ->
                        val siblings = pickerGroups
                        val index = siblings.indexOfFirst { it.id == group.id }
                        if (index >= 0) siblings.getOrNull(index + direction)?.let { selectGroup(it.id) }
                    }
                }
                title.addView(heading,LinearLayout.LayoutParams(0,-2,1f))
                if (MobileHomeLayout.chipHidden) title.addView(subscriptionAction(R.drawable.ic_mobile_add,getString(R.string.qmobile_add)) { addMenu(title) },LinearLayout.LayoutParams(dp(40),dp(48)))
                if (group.isSubscription) title.addView(subscriptionAction(R.drawable.ic_mobile_refresh,getString(R.string.qmobile_refresh)) { SubscriptionClient.refreshGroup(group.id,false) }.apply { isEnabled=!SubscriptionClient.states.value.containsKey(group.id); alpha=1f;nextRefreshButtons[group.id]=this },LinearLayout.LayoutParams(dp(40),dp(48)))
                title.addView(subscriptionAction(R.drawable.ic_mobile_test,getString(R.string.qmobile_tests)) { testMenu(ids.toLongArray(),group.displayName(),group.id,true) },LinearLayout.LayoutParams(dp(40),dp(48)))
                lateinit var more: ImageButton
                more=subscriptionAction(R.drawable.ic_mobile_more,getString(R.string.qmobile_more)) { groupMenu(group,more) }
                title.addView(more,LinearLayout.LayoutParams(dp(40),dp(48)))
                head.addView(title)
                // Which routing this subscription's servers run with, one line above its card and notes.
                // As wide as its text, so a press lights the line itself and not the whole width of the card.
                if (signature.route.isNotEmpty()) head.addView(text(signature.route,11f,muted).apply {
                    // Wraps rather than cutting the Xray part of the label off.
                    maxLines=3
                    setPaddingRelative(0,dp(4),dp(10),dp(4));compoundDrawablePadding=dp(6);gravity=Gravity.CENTER_VERTICAL
                    val icon=androidx.core.content.ContextCompat.getDrawable(requireContext(),if(signature.warpRoute) R.drawable.ic_warp_cloud else R.drawable.ic_mobile_route)?.mutate()?.apply { if(!signature.warpRoute) setTint(muted);setBounds(0,0,dp(14),dp(14)) }
                    setCompoundDrawablesRelative(icon,null,null,null)
                    contentDescription=signature.route
                    isFocusable=true;setOnClickListener { routePicker() };MobileFeedback.apply(this,radius=12f)
                },LinearLayout.LayoutParams(-2,-2).apply { marginStart=heading.paddingStart + names.paddingStart;bottomMargin=dp(4) })
                if (group.isSubscription && group.subOptions.showInfoCard) {
                    val quota=group.subInfo
                    val traffic=LinearLayout(requireContext()).apply { gravity=Gravity.CENTER_VERTICAL; setPadding(dp(12),0,dp(12),dp(8)) }
                    val infoUrl = SubscriptionAccessPolicy.browserInfoUrl(group, quota.webUrl)
                    if (infoUrl != null) {
                        traffic.addView(iconAction(R.drawable.ic_mobile_info,getString(R.string.qmobile_subscription_info)) {
                            val uri = android.net.Uri.parse(infoUrl)
                            if (uri.scheme == "https" || uri.scheme == "http") runCatching {
                                startActivity(Intent(Intent.ACTION_VIEW, uri))
                            }
                        },LinearLayout.LayoutParams(dp(32),dp(32)))
                    }
                    val bar=FrameLayout(requireContext()).apply { background=GradientDrawable().apply { setColor(toolbarColor); cornerRadius=dp(MobilePalette.rowDp).toFloat(); setStroke(1,MobilePalette.outline) } }
                    var usage=getString(R.string.qmobile_quota_unknown)
                    if (quota.valid && quota.hasQuota) {
                        val upload=quota.upload.coerceAtLeast(0); val download=quota.download.coerceAtLeast(0)
                        val bytes=if(download>Long.MAX_VALUE-upload) Long.MAX_VALUE else upload+download
                        val used=TrafficFormat.format(bytes)
                        val total=if(quota.total>0) TrafficFormat.format(quota.total) else "\u221e"
                        usage="$used / $total"
                    }
                    bar.addView(text(usage,11f).apply {
                        gravity=Gravity.CENTER; setPadding(dp(6),dp(2),dp(6),dp(2))
                        setSingleLine(true)
                        androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this,9,11,1,android.util.TypedValue.COMPLEX_UNIT_SP)
                    },FrameLayout.LayoutParams(-1,-1))
                    traffic.addView(bar,LinearLayout.LayoutParams(0,dp(28),1f).apply { marginStart=dp(8) })
                    if (quota.supportUrl.isNotBlank()) traffic.addView(iconAction(R.drawable.ic_mobile_globe,getString(R.string.qmobile_subscription_info)) {
                        val uri = android.net.Uri.parse(quota.supportUrl)
                        if (uri.scheme == "https" || uri.scheme == "http") runCatching { startActivity(Intent(Intent.ACTION_VIEW,uri)) }
                    },LinearLayout.LayoutParams(dp(32),dp(32)))
                    head.addView(traffic)
                    if (quota.expire > 0) head.addView(text(getString(R.string.qmobile_expiry,java.text.DateFormat.getDateInstance().format(java.util.Date(quota.expire*1000))),11f,muted).apply { setPadding(dp(14),0,dp(14),dp(8)) })
                    if (quota.announce.isNotBlank()) head.addView(text(quota.announce,12f,muted).apply {
                        setPadding(dp(14),0,dp(14),dp(10))
                        ellipsize=android.text.TextUtils.TruncateAt.END
                        maxLines=if(group.id in openNotes) Int.MAX_VALUE else 2
                        setOnClickListener {
                            if(!openNotes.add(group.id)) openNotes.remove(group.id)
                            maxLines=if(group.id in openNotes) Int.MAX_VALUE else 2
                        }
                    })
                }
                fun addRow(profile: ProxyEntity,selected: Long) {
                    val row = LinearLayout(requireContext()).apply {
                        gravity = Gravity.CENTER_VERTICAL; background = tile(profile.id == selected)
                        minimumHeight = dp(48)
                        isFocusable = true
                        setOnClickListener {
                            val previous = DataStore.selectedProxy
                            if (previous == profile.id) return@setOnClickListener
                            DataStore.selectedProxy = profile.id
                            if (DataStore.serviceState.canStop) requireContext().sendBroadcast(Intent(Action.SWITCH_PROFILE).setPackage(requireContext().packageName).putExtra(Action.EXTRA_PROFILE_ID, profile.id))
                            updateState()
                        }
                    }
                    nextProfileRows[profile.id]=row
                    val displayName=profile.displayName().trim()
                    // The first flag of the name moves to the badge, wherever it stands.
                    val shownFlag=MobileCountryFlags.first(displayName)
                    val badge=flagBadge(displayName)
                    row.addView(badge,LinearLayout.LayoutParams(dp(28),dp(28)).apply { marginStart=dp(10) })
                    val labels = LinearLayout(requireContext()).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(8), dp(5), dp(6), dp(5))
                    }
                    val title = shownFlag?.let { displayName.removeRange(it.range).replace("  ", " ").trim() } ?: displayName
                    labels.addView(text(title, 15f).apply {
                        setTypeface(typeface, Typeface.BOLD)
                        includeFontPadding = false
                        setPadding(0, 0, 0, dp(2))
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    labels.addView(text(profile.displaySubtitle(), 12f, muted).apply {
                        includeFontPadding = false
                        setPadding(0, 0, 0, 0)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
                    val pinnedServer=profile.id in pinnedProfileIds
                    if(pinnedServer) row.addView(ImageView(requireContext()).apply { setImageResource(R.drawable.ic_mobile_pin_small); imageTintList=android.content.res.ColorStateList.valueOf(muted); contentDescription=getString(R.string.qmobile_pinned) },LinearLayout.LayoutParams(dp(16),dp(16)))
                    if(profile.id in signature.warp) row.addView(ImageView(requireContext()).apply { setImageResource(R.drawable.ic_warp_cloud); contentDescription=ru("Трафик идёт через Cloudflare WARP") },LinearLayout.LayoutParams(dp(18),dp(18)).apply { marginStart=dp(6) })
                    val latency=FrameLayout(requireContext()).apply { tag=profile.latency }
                    nextLatencyViews[profile.id]=latency
                    row.addView(latency,LinearLayout.LayoutParams(dp(62),dp(32)))
                    // The selector's panel also has a button of its own; the swipe action stays.
                    if(profile.type=="autoselector") row.addView(ImageView(requireContext()).apply { setImageResource(R.drawable.ic_baseline_show_chart_24); imageTintList=android.content.res.ColorStateList.valueOf(muted); setPadding(dp(6),dp(6),dp(6),dp(6)); contentDescription=getString(R.string.autosel_stats_title); setOnClickListener { startActivity(AutoSelectorStatusActivity.intent(requireContext(),profile.id)) } },LinearLayout.LayoutParams(dp(32),dp(32)))
                    if(SubscriptionAccessPolicy.canEditServerConfig(group)) row.addView(ImageView(requireContext()).apply { setImageResource(R.drawable.ic_mobile_chevron); setPadding(dp(6),dp(6),dp(6),dp(6)); contentDescription=getString(R.string.qmobile_edit); setOnClickListener { startActivity(profile.profileSettingsIntent(requireContext(),group.isSubscription)) } },LinearLayout.LayoutParams(dp(32),dp(32)))
                    val swipe = MobileSwipeTile(requireContext(), row, { listOfNotNull(
                        // ThroneForAndroid's selector panel: each member's checks, and a member picked by hand.
                        if(profile.type=="autoselector") iconAction(R.drawable.ic_baseline_show_chart_24,getString(R.string.autosel_stats_title),Color.rgb(105,93,176)) {
                            openSwipe?.closeActions(); startActivity(AutoSelectorStatusActivity.intent(requireContext(),profile.id))
                        } else null,
                        iconAction(R.drawable.ic_mobile_test,getString(R.string.qmobile_tests),Color.rgb(36,171,85)) { openSwipe?.closeActions(); testMenu(longArrayOf(profile.id),profile.displayName(),group.id) },
                        iconAction(R.drawable.ic_mobile_globe, getString(R.string.service_check), Color.rgb(78,110,171)) {
                            openSwipe?.closeActions()
                            profileServiceCheck(profile)
                        },
                        if(SubscriptionAccessPolicy.canCopyOrShareServer(group)) iconAction(R.drawable.ic_mobile_share,getString(R.string.qmobile_share),Color.rgb(60,132,190)) { shareProfile(profile, group) } else null,
                        iconAction(if(pinnedServer) R.drawable.ic_mobile_pin_off else R.drawable.ic_mobile_pin,getString(if(pinnedServer) R.string.qmobile_unpin else R.string.qmobile_pin),Color.rgb(201,140,40)) { openSwipe?.closeActions(); togglePinnedProfile(profile.id) },
                        iconAction(R.drawable.ic_mobile_delete,getString(R.string.qmobile_delete),Color.rgb(220,66,61)) {
                            viewLifecycleOwner.lifecycleScope.launch {
                                val result=withContext(Dispatchers.IO) { ProfileManager.batchDeleteProfiles(listOf(profile.id),stopRunning=true) }
                                if(!result.ok) Toast.makeText(requireContext(),R.string.qmobile_delete_failed,Toast.LENGTH_LONG).show()
                                else if(profile.type=="qwdtt" && profile.id !in result.kept) app.rawline.mobile.ktx.runOnDefaultDispatcher {
                                    if(app.rawline.mobile.deploy.QwdttProfileApi.releaseDeleted(listOf(profile))>0) withContext(Dispatchers.Main) {
                                        Toast.makeText(app.rawline.mobile.ktx.app,ru("Устройство отвязано от сервера"),Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }) }).apply {
                        trailingActionCount = 2
                        autoCloseMs = 3000
                        onOpened={ opened -> openSwipe?.takeIf { it!==opened }?.closeActions(); openSwipe=opened }
                    }
                    profileDrag.bind(row,swipe,profile.id)
                    if(activeProfileDrag?.draggedId==profile.id) swipe.visibility=View.INVISIBLE
                    rows.addView(swipe,built, LinearLayout.LayoutParams(-1,-2).apply { setMargins(dp(8),0,dp(8),dp(3)) })
                    built++
                }
                // As many as reach the place the list returns to; the others follow once these are on the screen.
                val place=if(previousGroup==group.id) maxOf(previousPosition ?: 0,groupScrollPositions[group.id] ?: 0) else groupScrollPositions[group.id] ?: 0
                val first=if(pendingMovedProfile!=null) visibleProfiles.size else minOf(visibleProfiles.size,FIRST_ROWS+place/dp(48))
                for(index in 0 until first) {
                    // Give input and animation callbacks a turn even when a page contains complex rows.
                    if(previousStructure!=null && index>0 && index%12==0) kotlinx.coroutines.delay(1)
                    addRow(visibleProfiles[index],selected)
                }
                if(first<visibleProfiles.size) rest={
                    while(built<visibleProfiles.size && (chosenGroup==null || chosenGroup==group.id)) {
                        val next=visibleProfiles.subList(built,minOf(built+ROWS_PER_FRAME,visibleProfiles.size))
                        withContext(Dispatchers.Default) { next.forEach { it.displayName();it.displayProtocol() } }
                        // One small batch a frame, so scrolling and animations stay smooth meanwhile.
                        kotlinx.coroutines.android.awaitFrame()
                        next.forEach { profile ->
                            addRow(profile,renderedSelectedProxy)
                            nextLatencyViews[profile.id]?.let { latencyViews[profile.id]=it }
                            nextProfileRows[profile.id]?.let { profileRows[profile.id]=it }
                        }
                        updateLatencies()
                    }
                    built==visibleProfiles.size
                }
                if(!signature.collapsed && ids.size>MobileProfilePaging.PAGE_SIZE) {
                    val paging=LinearLayout(requireContext()).apply { gravity=Gravity.CENTER_VERTICAL }
                    fun pageButton(label:Int,target:Int,enabled:Boolean)=action(getString(label)) {
                        profilePages[group.id]=target;refresh()
                    }.apply { isEnabled=enabled;alpha=if(enabled) 1f else .4f;setPadding(dp(8),dp(12),dp(8),dp(12)) }
                    paging.addView(pageButton(R.string.dashboard_previous_servers,window.page-1,window.hasPrevious),LinearLayout.LayoutParams(-2,-2))
                    paging.addView(text(getString(R.string.dashboard_server_page,window.start+1,window.end,window.total),12f,muted).apply { gravity=Gravity.CENTER;setPadding(dp(4),dp(12),dp(4),dp(12)) },LinearLayout.LayoutParams(0,-2,1f))
                    paging.addView(pageButton(R.string.dashboard_next_servers,window.page+1,window.hasNext),LinearLayout.LayoutParams(-2,-2))
                    rows.addView(paging)
                }
                rows.visibility=if(signature.collapsed) View.GONE else View.VISIBLE
                if(hasServers && ids.isEmpty()) rows.addView(text(getString(if(groups.any { it.first.isSubscription }) R.string.qmobile_group_empty else R.string.qmobile_empty),14f,muted).apply { gravity=Gravity.CENTER })
                box.addView(rows)

                box.layoutParams=LinearLayout.LayoutParams(-1,-2).apply { topMargin=if(firstGroup) 0 else dp(16) }
                nextGroupViews[group.id]=signature to box
                groupHeads[group.id]=head
                desired.add(box)
                firstGroup = false
            }
            // A retained box keeps its header, which has to follow it into a rebuilt screen.
            serverHeader?.let { pinned ->
                groupHeads.keys.retainAll(setOf(focusedGroup))
                val head=groupHeads[focusedGroup]
                if(head==null) pinned.removeAllViews()
                else if(head.parent!==pinned) {
                    (head.parent as? ViewGroup)?.removeView(head)
                    pinned.removeAllViews()
                    pinned.addView(head,FrameLayout.LayoutParams(-1,-2))
                }
            }
            val restorePosition = if (previousGroup == focusedGroup) {
                if (previousScroll === serverScroll && !serverScrollRestorePending) serverScroll.scrollY
                else groupScrollPositions[focusedGroup] ?: previousPosition ?: 0
            } else groupScrollPositions[focusedGroup] ?: 0
            serverColumn.childrenList().filter { it !in desired }.forEach { serverColumn.removeView(it) }
            desired.forEachIndexed { index, box ->
                (box.layoutParams as LinearLayout.LayoutParams).topMargin=if(index==0) 0 else dp(16)
                if(serverColumn.getChildAt(index) !== box) {
                    (box.parent as? ViewGroup)?.removeView(box)
                    serverColumn.addView(box,index)
                }
            }
            // Publish the selection only after its description and profile list are ready to draw.
            pickerGroups=groups.map { it.first }
            groupChip?.text=pickerGroups.firstOrNull { it.id==focusedGroup }?.displayName().orEmpty()
            groupDrag.prune()
            nextProfileReorders[focusedGroup]?.let { renderGroupStrip(pickerGroups,focusedGroup,it,groupDrag) }
            renderedGroupId=focusedGroup
            groupScrollPositions[focusedGroup] = restorePosition
            serverScrollRestorePending = true
            // Restore before drawing, after layout knows the new row heights.
            serverScroll.viewTreeObserver.addOnPreDrawListener(object: android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    serverScroll.viewTreeObserver.removeOnPreDrawListener(this)
                    if (serverScroll !== serverScrollView || renderedGroupId != focusedGroup ||
                        !serverScrollRestorePending || groupScrollPositions[focusedGroup] != restorePosition) return true
                    serverScroll.scrollTo(0,restorePosition)
                    groupScrollPositions[focusedGroup] = serverScroll.scrollY
                    serverScrollRestorePending = false
                    pendingMovedProfile?.let { nextProfileRows[it] }?.let { row ->
                        pendingMovedProfile=null
                        row.post { row.requestRectangleOnScreen(android.graphics.Rect(0,0,row.width,row.height),false) }
                    }
                    return true
                }
            })
            latencyViews.clear();latencyViews.putAll(nextLatencyViews)
            profileRows.clear();profileRows.putAll(nextProfileRows)
            groupViews.clear();groupViews.putAll(nextGroupViews)
            refreshButtons.clear();refreshButtons.putAll(nextRefreshButtons)
            profileReorders.clear();profileReorders.putAll(nextProfileReorders)
            updateSubscriptionButtons()
            updateLatencies()
            updateState()
            // Commit only a completed render: a cancelled page build must be retried.
            renderedStructure=structure
            if (focusConnectOnRender && resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION) {
                focusConnectOnRender=false
                power?.takeIf { it.isClickable }?.post { power?.requestFocus() }
            }
            completed=true
            rest?.let { build ->
                var whole=false
                try { whole=build() } finally {
                    // Left half-way: the next refresh builds this list anew.
                    if(!whole) { groupViews.remove(focusedGroup);renderedStructure=null }
                }
            }
            } finally {
                if(!completed) { renderedStructure=null;if(!reordering) chromeKey=null }
                if(refreshPending) {
                    refreshPending=false
                    view?.post { refresh() }
                }
            }
        }
    }
    private fun checkCurrentConnection() {
        if(!DataStore.serviceState.connected || currentTestArmed) return
        val session=TestSessionClient.state.value
        val accepted=if(session.running) session.testCurrent && session.kind==TestSpec.KIND_URL
            else TestSessionClient.startCurrent(TestSpec.KIND_URL)
        if(!accepted) return
        currentResultJob?.cancel(); currentResultJob=null
        currentTestArmed=true
        currentPing=getString(R.string.qmobile_ping_checking)
        currentCheck?.text=currentPing
        updateState()
    }
    fun updateState() {
        if(!isAdded || !isResumed || isHidden || power==null) return
        if(renderedSelectedProxy != DataStore.selectedProxy) {
            val previous = renderedSelectedProxy
            renderedSelectedProxy=DataStore.selectedProxy
            for (id in listOf(previous, renderedSelectedProxy)) profileRows[id]?.let { row ->
                row.background = tile(id == renderedSelectedProxy)
                MobileFeedback.apply(row)
            }
        }
        val state = DataStore.serviceState
        if(!state.connected || currentPingConnectionAt != DataStore.mobileConnectedAt || lastSubscriptionRefresh != SubscriptionReportDialog.refreshEpoch) {
            lastSubscriptionRefresh = SubscriptionReportDialog.refreshEpoch
            currentPing=null; currentTestArmed=false
            currentResultJob?.cancel(); currentResultJob=null
            currentPingConnectionAt=if(state.connected) DataStore.mobileConnectedAt else 0L
            currentCheck?.text=getString(R.string.qmobile_check_connection)
        }
        power?.isEnabled = state != app.rawline.mobile.bg.BaseService.State.Stopping
        // The row under the button holds nothing while disconnected: it gives its room to the list; the dock's speeds keep theirs.
        sheetSpeed?.visibility=if(state.connected) View.VISIBLE else if(sheetSpeed?.getTag(R.id.home_part)!=null) View.GONE else View.INVISIBLE
        if(!state.connected) { lastDown=0L;lastUp=0L }
        val stopping = state == app.rawline.mobile.bg.BaseService.State.Stopping
        modeSwitches.forEach { (mode,switch) ->
            // Stopping still owns the old interface. Only Stopped confirms teardown.
            switch.isChecked = (state.canStop || stopping) &&
                DataStore.serviceMode == app.rawline.mobile.ui.settings.ServiceModes.ofSwitch(mode)
            switch.isEnabled = !stopping
        }
        val test=TestSessionClient.state.value
        val testing=test.running && test.kind==TestSpec.KIND_URL
        val snapshot=if(testing && !test.testCurrent) nativeTest?.takeIf {
            test.rows.containsKey(it.profileId) && test.rows[it.profileId]?.phase!=app.rawline.mobile.ui.test.RowPhase.DONE
        } else nativeConnection?.takeIf {
            it.profileId==(if(state.connected) DataStore.currentProfile else DataStore.selectedProxy)
        }
        val stage=if(testing && test.testCurrent) null else snapshot?.stage
        val caption=if(state == app.rawline.mobile.bg.BaseService.State.Stopping) getString(R.string.stopping)
        else if(testing || state.canStop || state.connected) getString(when(stage) {
            app.rawline.mobile.bg.carrier.NativeConnectionStage.AUTH_MAX -> R.string.mrtt_auth_max
            app.rawline.mobile.bg.carrier.NativeConnectionStage.BIND_MAX -> R.string.mrtt_bind_max
            app.rawline.mobile.bg.carrier.NativeConnectionStage.BIND_VK -> R.string.mrtt_bind_vk
            app.rawline.mobile.bg.carrier.NativeConnectionStage.AUTH_TEAMS -> R.string.mrtt_auth_teams
            app.rawline.mobile.bg.carrier.NativeConnectionStage.AUTHORIZING -> R.string.qmobile_vk_authorizing
            app.rawline.mobile.bg.carrier.NativeConnectionStage.CAPTCHA -> R.string.qmobile_vk_captcha
            app.rawline.mobile.bg.carrier.NativeConnectionStage.WAITING_VK -> R.string.qmobile_vk_waiting
            app.rawline.mobile.bg.carrier.NativeConnectionStage.RECONNECTING -> R.string.qmobile_reconnecting
            app.rawline.mobile.bg.carrier.NativeConnectionStage.TURN_CREDENTIALS -> R.string.native_turn_credentials
            app.rawline.mobile.bg.carrier.NativeConnectionStage.SMART_CAPTCHA -> R.string.native_smart_captcha
            app.rawline.mobile.bg.carrier.NativeConnectionStage.TURN -> R.string.native_turn
            app.rawline.mobile.bg.carrier.NativeConnectionStage.HANDSHAKE -> R.string.native_handshake
            app.rawline.mobile.bg.carrier.NativeConnectionStage.WORKERS -> R.string.native_workers
            app.rawline.mobile.bg.carrier.NativeConnectionStage.PREPARING, app.rawline.mobile.bg.carrier.NativeConnectionStage.CONNECTING -> R.string.qmobile_connecting
            else -> if(testing || currentTestArmed) R.string.qmobile_ping_checking else if(state.connected) R.string.qmobile_connected else R.string.qmobile_connecting
        }) else ""
        val description=getString(R.string.qmobile_connect) + ", " + caption.ifEmpty { getString(R.string.qmobile_disconnected) }
        power?.setTextColor(muted)
        (power?.background as? MobilePowerArtwork)?.connecting=state==app.rawline.mobile.bg.BaseService.State.Connecting
        currentCheck?.visibility=if(state.connected) View.VISIBLE else View.INVISIBLE
        power?.apply {
            val artwork = background as? MobilePowerArtwork
            val accessibleLabel = if (artwork == null && state.connected) getString(R.string.home_connections) else description
            if (contentDescription != accessibleLabel) contentDescription = accessibleLabel
            if (artwork == null) {
                isClickable = state.connected
                isFocusable = state.connected
            } else if (artwork.connected != state.connected) {
                artwork.connected = state.connected
                val action = androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CONTEXT_CLICK
                if (state.connected) androidx.core.view.ViewCompat.replaceAccessibilityAction(this, action, getString(R.string.home_connections)) { _, _ -> openConnections(); true }
                else androidx.core.view.ViewCompat.removeAccessibilityAction(this, action.id)
            }
            // The cell in a removed switch's place keeps its own alignment.
            if(tag!=SWITCH_CELL) { textSize=13f;gravity=Gravity.CENTER;setPadding(0,if(background is MobilePowerArtwork) dp(75*MobileHomeLayout.orbSize(false)/188) else dp(8),0,0) }
            val seconds=((android.os.SystemClock.elapsedRealtime()-DataStore.mobileConnectedAt)/1000).coerceAtLeast(0)
            if(background !is MobilePowerArtwork) {
                val elapsed=String.format(java.util.Locale.ROOT,"%02d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60)
                val workers=snapshot?.takeIf { it.total>0 && !testing }?.let { "  ${it.active}/${it.total}" }.orEmpty()
                val (group,server)=if(state.connected) runningServer() else "" to ""
                // A line each, cut to the width on its own: a long subscription name no longer pushes the server out.
                val room=(width-totalPaddingLeft-totalPaddingRight).toFloat()
                val first=caption.ifEmpty { getString(R.string.qmobile_orb_idle) }+(if(state.connected) "  $elapsed" else "")+workers
                // Half a row is narrow for the state and the time: the time alone then, it says connected by itself.
                val label=listOf(if(state.connected && room>0f && paint.measureText(first)>room) elapsed+workers else first,group,server)
                    .filter { it.isNotEmpty() }
                    .joinToString("\n") { if(room>0f && tag != SWITCH_CELL) android.text.TextUtils.ellipsize(it,paint,room,android.text.TextUtils.TruncateAt.END).toString() else it }
                if(text.toString()!=label) text=label
            }
            val fontSize=textSize
            (background as? MobilePowerArtwork)?.apply {
                captionSize=fontSize
                statusText=caption
                elapsedText=String.format(java.util.Locale.ROOT,"%02d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60)
                // Running workers out of those started, as the original WDTT/qWDTT/CSQTT apps show them.
                workersText=snapshot?.takeIf { it.total>0 && !testing }?.let { "${it.active}/${it.total}" }.orEmpty()
                if(this is MobileOrbArtwork) {
                    // The selected subscription and server, connected or not, on their own line under the button.
                    val (group,server)=runningServer()
                    groupText=group;serverText=server
                } else serverText=if(state.connected) runningServer().let { (group,server) -> if(group.isEmpty()) server else "[$group] $server" } else ""
            }
        }
    }
    private var runningServerCache: Pair<Pair<Long,Long>,Pair<String,String>>?=null
    private fun openConnections() {
        if (DataStore.serviceState.connected && !powerCovered())
            host().displayFragment(CurrentConnectionsFragment())
    }
    /** The subscription and the server in use, looked up once per selection. */
    private fun runningServer(): Pair<String,String> {
        // The choice first: the running profile changes only once the service has reloaded, a second later.
        val id=DataStore.selectedProxy.takeIf { it>0 } ?: DataStore.currentProfile
        // A running auto selector names the server it chose and that server's own subscription: without the
        // notification (Android TV has none) nothing else tells where the traffic goes.
        val selector=app.rawline.mobile.bg.autoselector.AutoSelectorClient.status.value
        val chosen=selector.selectedId.takeIf { selector.selectorId==id && it>0 } ?: -1L
        runningServerCache?.takeIf { it.first==(id to chosen) }?.let { return it.second }
        val names=runCatching {
            val dao=app.rawline.mobile.database.SagerDatabase.proxyDao
            val profile=dao.getById(id) ?: return@runCatching "" to ""
            val member=if(chosen>0) dao.getById(chosen) else null
            val shown=member ?: profile
            app.rawline.mobile.database.SagerDatabase.groupDao.getById(shown.groupId)?.displayName().orEmpty() to
                (if(member!=null) profile.displayName()+" → "+member.displayName() else profile.displayName())
        }.getOrNull() ?: ("" to "")
        runningServerCache=(id to chosen) to names
        return names
    }
    private fun updateLatencies() {
        val state=TestSessionClient.state.value
        latencyViews.forEach { (id, holder) ->
            val result=state.rows[id].takeUnless { state.testCurrent }
            val busy=id in TestSessionClient.queuedProfiles.value || (state.running && result != null && result.phase != app.rawline.mobile.ui.test.RowPhase.DONE)
            val serviceCheck = busy && state.kind == TestSpec.KIND_SERVICE
            val pingResult = result.takeUnless { state.kind == TestSpec.KIND_SERVICE }
            val latency=pingResult?.takeIf { it.ok }?.latency ?: (holder.tag as? Int ?: 0)
            // A failed test is stored as -1: the mark stays after the session that made it is gone.
            val unavailable=pingResult?.failed==true || (pingResult?.error?.isNotEmpty()==true && !ProxyEntity.isTestAborted(pingResult.error)) ||
                (pingResult==null && !busy && holder.tag as? Int == -1)
            val label=if(unavailable) getString(R.string.qmobile_unavailable) else if(latency>0) "$latency ms" else ""
            val marker = if (serviceCheck) "service:$label" else if (busy) "busy" else label
            val previous=holder.contentDescription?.toString()
            if(previous==marker) return@forEach
            holder.contentDescription=marker
            val labelWidth = if (label.isEmpty()) 0 else
                (android.text.TextPaint().apply { textSize=12f*resources.displayMetrics.scaledDensity }.measureText(label)+dp(8)).toInt().coerceAtMost(dp(90))
            holder.layoutParams=holder.layoutParams.apply {
                width = if (serviceCheck) dp(24) + labelWidth else if (busy) dp(28) else labelWidth
            }
            holder.removeAllViews()
            if (serviceCheck) holder.addView(LinearLayout(requireContext()).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(ServiceCheckIndicator(context), LinearLayout.LayoutParams(dp(24), dp(24)))
                if (labelWidth > 0) addView(text(label, 12f, ProxyEntity.latencyColor(latency)).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, 0)
                    includeFontPadding = false
                }, LinearLayout.LayoutParams(labelWidth, -1))
            }, FrameLayout.LayoutParams(-1, -1))
            else if(busy) holder.addView(ProgressBar(requireContext()).apply {
                indeterminateTintList=android.content.res.ColorStateList.valueOf(blue)
            },FrameLayout.LayoutParams(dp(20),dp(20),Gravity.CENTER))
            else holder.addView(text(label,12f,if(unavailable) muted else ProxyEntity.latencyColor(latency)).apply {
                gravity=Gravity.CENTER;setPadding(0,0,0,0);includeFontPadding=false
                if(previous=="busy") { alpha=0f;animate().alpha(1f).setDuration(120).start() }
            },FrameLayout.LayoutParams(-1,-1))
        }
    }
    private fun profileServiceCheck(profile: ProxyEntity) {
        viewLifecycleOwner.lifecycleScope.launch {
            val stored = withContext(Dispatchers.IO) { ProfileManager.getProfile(profile.id) } ?: return@launch
            if (stored.serviceChecks.isEmpty()) {
                startServiceCheck(listOf(stored.id), stored.groupId)
            } else {
                MobileAlertDialogBuilder(requireContext())
                    .setItems(arrayOf(getString(R.string.service_check_results), getString(R.string.service_check))) { _, choice ->
                        if (choice == 0) ServiceCheckDialog.show(requireContext(), stored.displayName(), stored.serviceChecks)
                        else startServiceCheck(listOf(stored.id), stored.groupId)
                    }.show()
            }
        }
    }

    private fun startServiceCheck(ids: List<Long>, groupId: Long) {
        if (!TestSessionClient.startProfiles(TestSpec.KIND_SERVICE, ids, groupId)) {
            Toast.makeText(requireContext(), R.string.profiles_test_busy, Toast.LENGTH_SHORT).show()
        }
    }

    private fun testMenu(ids: LongArray, label: String, gid: Long, wholeGroup: Boolean=false) {
        TestSessionClient.start(TestSpec(TestSpec.KIND_URL, profileIds=ids,scopeLabel=label,sortGroupId=if(wholeGroup) gid else 0L),gid)
        // A repeated ping starts its spinner over at once.
        ids.forEach { latencyViews[it]?.contentDescription=null }
        updateLatencies()
    }
    private val importFile = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) SubscribeFlows.importFile(requireActivity(), uri)
    }
    private fun importClipboard() {
        val clip = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val value = clip.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(requireContext())?.toString()
        if (!value.isNullOrBlank()) SubscribeFlows.importText(requireActivity(), value)
        else Toast.makeText(requireContext(), R.string.qmobile_clipboard_empty, Toast.LENGTH_SHORT).show()
    }
    private fun pinnedGroups() = DataStore.mobilePinnedGroups.split(',').mapNotNull { it.toLongOrNull() }.toSet()
    private fun pinnedProfiles() = PinnedServers.ids()
    private fun togglePinnedProfile(id:Long) {
        PinnedServers.toggle(id)
        renderedStructure=null
        refresh()
    }
    private fun shareChoice(swipe:MobileSwipeTile,label:String,icon:Int,callback:()->Unit):View {
        val ink=foregroundColor
        return LinearLayout(requireContext()).apply {
            orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;isFocusable=true;contentDescription=label;background=MobilePalette.actionShape(context,Color.rgb(105,93,176))
            setOnClickListener { swipe.closeActions();callback() }
            addView(ImageView(requireContext()).apply { setImageResource(icon);imageTintList=android.content.res.ColorStateList.valueOf(ink);importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO },LinearLayout.LayoutParams(dp(23),dp(23)))
            addView(text(label,10f,ink).apply { setPadding(0,dp(4),0,0);maxLines=1;includeFontPadding=false;gravity=Gravity.CENTER;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO })
        }
    }
    /** The ways to pass a subscription on: its address, a QR code, or the profiles it holds. */
    private fun shareGroup(group:ProxyGroup,swipe:MobileSwipeTile) {
        val canShareUrl = SubscriptionAccessPolicy.canCopyOrShareSubscriptionUrl(group)
        val canExport = SubscriptionAccessPolicy.canExportServerConfig(group)
        if (!canShareUrl && !canExport) {
            swipe.closeActions()
            Toast.makeText(requireContext(), R.string.managed_action_blocked, Toast.LENGTH_SHORT).show()
            return
        }
        fun copy(value:String) { Toast.makeText(requireContext(),if(SagerNet.trySetPrimaryClip(value)) R.string.action_export_msg else R.string.action_export_err,Toast.LENGTH_SHORT).show() }
        fun copyLinks(deep:Boolean) {
            viewLifecycleOwner.lifecycleScope.launch {
                val fresh = withContext(Dispatchers.IO) { GroupRepo.get(group.id) }
                if (!SubscriptionAccessPolicy.canExportServerConfig(fresh)) {
                    Toast.makeText(requireContext(), R.string.managed_action_blocked, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                copy(withContext(Dispatchers.IO) {
                    ProfileManager.members(group.id).map { if(deep) it.exportJsonLink() else it.exportLink().ifEmpty { it.exportJsonLink() } }.filter { it.isNotEmpty() }.joinToString("\n")
                })
            }
        }
        val choices=mutableListOf<View>()
        if(canShareUrl && group.isSubscription && group.url.isNotBlank()) {
            choices+=shareChoice(swipe,"URL",R.drawable.ic_mobile_link) { copy(group.url) }
            choices+=shareChoice(swipe,getString(R.string.qmobile_qr),R.drawable.ic_mobile_qr) { app.rawline.mobile.widget.QRCodeDialog(group.url,group.displayName()).show(parentFragmentManager,"group-qr") }
        }
        if(canExport) {
            choices+=shareChoice(swipe,getString(R.string.qmobile_group_profiles),R.drawable.ic_mobile_copy_outline) { copyLinks(false) }
            choices+=shareChoice(swipe,"JSON",R.drawable.ic_mobile_json) { copyLinks(true) }
        }
        if (choices.isEmpty()) {
            swipe.closeActions()
            Toast.makeText(requireContext(), R.string.managed_action_blocked, Toast.LENGTH_SHORT).show()
            return
        }
        swipe.showShareChoices(*choices.toTypedArray())
    }
    private fun shareProfile(profile:ProxyEntity, group: ProxyGroup) {
        val swipe=openSwipe ?: return
        if (!SubscriptionAccessPolicy.canCopyOrShareServer(group)) {
            swipe.closeActions()
            Toast.makeText(requireContext(), R.string.managed_action_blocked, Toast.LENGTH_SHORT).show()
            return
        }
        fun option(label:String,icon:Int,callback:()->Unit)=shareChoice(swipe,label,icon,callback)
        fun copy(value:String) { Toast.makeText(requireContext(),if(SagerNet.trySetPrimaryClip(value)) R.string.action_export_msg else R.string.action_export_err,Toast.LENGTH_SHORT).show() }
        val link=profile.exportLink().ifBlank { profile.exportJsonLink() }
        val options = mutableListOf(
            option("URL",R.drawable.ic_mobile_link) { copy(link) },
            option(getString(R.string.qmobile_qr),R.drawable.ic_mobile_qr) { app.rawline.mobile.widget.QRCodeDialog(link,profile.displayName()).show(parentFragmentManager,"profile-qr") },
            option("JSON",R.drawable.ic_mobile_json) { copy(org.json.JSONObject(profile.outbound.exportToJson().toCompact()).toString(2)) },
        )
        if ((profile.outbound as? app.rawline.mobile.outbound.types.WireGuard)?.exportWireGuardConf() != null)
            options += option(getString(R.string.wireguard_export), R.drawable.ic_mobile_json) { host().exportWireGuard(profile.id) }
        swipe.showShareChoices(*options.toTypedArray())
    }
    private fun groupMenu(group: ProxyGroup, anchor: View) {
        val dialog=MobileSheetDialog(requireContext())
        val body=LinearLayout(requireContext()).apply {
            orientation=LinearLayout.VERTICAL; setPadding(dp(16),dp(12),dp(16),dp(24)); setBackgroundColor(backgroundColor)
        }
        val handle=FrameLayout(requireContext()).apply {
            contentDescription=getString(android.R.string.cancel);isFocusable=true;setOnClickListener { dialog.dismiss() }
            addView(View(requireContext()).apply { background=GradientDrawable().apply { setColor(muted);cornerRadius=dp(2).toFloat() } },
                FrameLayout.LayoutParams(dp(40),dp(4),Gravity.CENTER))
        }
        body.addView(handle,LinearLayout.LayoutParams(-1,dp(48)))
        body.addView(text(group.displayName(),18f).apply { setTypeface(typeface,Typeface.BOLD) })
        fun entry(label:String,icon:Int,action:()->Unit) {
            val row=LinearLayout(requireContext()).apply { gravity=Gravity.CENTER_VERTICAL; minimumHeight=dp(56);background=tile(); isFocusable=true; contentDescription=label; setOnClickListener { dialog.dismiss();action() }; MobileFeedback.apply(this) }
            row.addView(ImageView(requireContext()).apply { setImageResource(icon); imageTintList=android.content.res.ColorStateList.valueOf(blue) },LinearLayout.LayoutParams(dp(26),dp(26)).apply { marginStart=dp(14) })
            row.addView(text(label,17f).apply { gravity=Gravity.CENTER_VERTICAL; setTypeface(typeface,Typeface.BOLD) },LinearLayout.LayoutParams(-1,-2))
            body.addView(row,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(8) })
        }
        if(group.isSubscription) entry(getString(R.string.qmobile_refresh),R.drawable.ic_mobile_refresh) { SubscriptionClient.refreshGroup(group.id,false) }
        if(group.subOptions.routingProvider.isNotBlank() || group.isManaged) entry(getString(R.string.provider_routing_title),R.drawable.ic_mobile_route) {
            val openDetails = app.rawline.mobile.ui.route.RouteQuickSwitch.managedRoutingTarget(group)?.second == true
            startActivity(Intent(requireContext(),ProviderRoutingActivity::class.java).putExtra("groupId",group.id).putExtra("details",openDetails))
        }
        entry(getString(R.string.qmobile_ping),R.drawable.ic_mobile_test) { viewLifecycleOwner.lifecycleScope.launch { val ids=withContext(Dispatchers.IO) { SagerDatabase.proxyDao.getByGroup(group.id).map { it.id }.toLongArray() };testMenu(ids,group.displayName(),group.id,true) } }
        entry(getString(R.string.service_check), R.drawable.ic_baseline_check_circle_24) {
            viewLifecycleOwner.lifecycleScope.launch {
                val ids = withContext(Dispatchers.IO) { ProfileManager.memberIds(group.id) }
                if (ids.isEmpty()) return@launch
                ProfileTests.confirmService(requireContext(), ids.size) { startServiceCheck(ids, group.id) }
            }
        }
        entry(getString(R.string.compound_test), R.drawable.ic_baseline_layers_24) {
            viewLifecycleOwner.lifecycleScope.launch {
                val ids = withContext(Dispatchers.IO) { ProfileManager.memberIds(group.id) }
                CompoundTestDialog.start(requireContext(), ids, group.id) {
                    Toast.makeText(context ?: return@start, R.string.profiles_test_busy, Toast.LENGTH_SHORT).show()
                }
            }
        }
        entry(getString(R.string.qmobile_search),R.drawable.ic_baseline_manage_search_24) { searchGroup(group) }
        if(group.isSubscription && SubscriptionAccessPolicy.canEditServerConfig(group)) entry(getString(R.string.profiles_resolve_domains),R.drawable.ic_action_dns) {
            requireContext().confirmAction(getString(R.string.confirm_resolve_domains),getString(R.string.confirm_resolve_domains_message,group.displayName()),R.string.confirm_resolve) {
                viewLifecycleOwner.lifecycleScope.launch {
                    val report=try { SubscriptionClient.groupAction(group.id,SubscriptionQueue.ACTION_RESOLVE_DOMAINS) } catch(e:Exception) { app.rawline.mobile.ktx.Logs.w(e);e.readableMessage }
                    if(report.isNotBlank()) MobileAlertDialogBuilder(requireContext()).setMessage(report).setPositiveButton(android.R.string.ok,null).show()
                    refresh()
                }
            }
        }
        entry(getString(R.string.settings),R.drawable.ic_mobile_settings) { editGroup(group,true) }
        entry(getString(R.string.connection_test_clear_results),R.drawable.ic_mobile_clear_test) {
            viewLifecycleOwner.lifecycleScope.launch {
                withContext(Dispatchers.IO) { ProfileManager.clearGroupTestResults(group.id) }
                refresh()
            }
        }
        entry(getString(R.string.clear_traffic_statistics),R.drawable.ic_mobile_clear_stats) {
            viewLifecycleOwner.lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    val ids=ProfileManager.memberIds(group.id).toLongArray()
                    runCatching { host().connection.service?.resetTraffic(ids) }.onFailure { app.rawline.mobile.ktx.Logs.w(it) }
                    ProfileManager.resetTraffic(ids)
                }
                refresh()
            }
        }
        val pinned=group.id in pinnedGroups()
        entry(getString(if(pinned) R.string.qmobile_unpin else R.string.qmobile_pin),if(pinned) R.drawable.ic_mobile_pin_off else R.drawable.ic_mobile_pin) { val ids=pinnedGroups().toMutableSet();if(pinned) ids.remove(group.id) else ids.add(group.id);DataStore.mobilePinnedGroups=ids.joinToString(",");refresh() }
        entry(getString(R.string.qmobile_delete),R.drawable.ic_mobile_delete) {
            viewLifecycleOwner.lifecycleScope.launch {
                val previous=groupAfterRemoval(renderedGroupOrder,group.id)
                val deleted=withContext(Dispatchers.IO) { GroupRepo.delete(group.id,previous) }
                if(!deleted) Toast.makeText(requireContext(),R.string.qmobile_delete_failed,Toast.LENGTH_LONG).show()
            }
        }
        dialog.setContentView(androidx.core.widget.NestedScrollView(MobilePalette.scrollContext(requireContext())).apply {
            isHorizontalScrollBarEnabled=false
            clipToPadding=false
            addView(body,FrameLayout.LayoutParams(-1,-2))
        })
        val bars=view?.let { ViewCompat.getRootWindowInsets(it)?.getInsets(WindowInsetsCompat.Type.systemBars()) }
        val height=view?.height?.takeIf { it>0 } ?: resources.displayMetrics.heightPixels
        dialog.behavior.maxHeight=(height-(bars?.top ?: 0)-(bars?.bottom ?: 0)-dp(16)).coerceAtLeast(1)
        dialog.behavior.state=com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        dialog.show()
    }
    private val SEARCH_LIMIT = 200

    /** The group's servers matching a name or address, picked as a tap on the list picks them. */
    private fun searchGroup(group: ProxyGroup) {
        val dialog=MobileSheetDialog(requireContext())
        val body=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(16),dp(16),dp(16),dp(24)); setBackgroundColor(backgroundColor) }
        body.addView(text(group.displayName(),18f).apply { setTypeface(typeface,Typeface.BOLD) })
        val field=EditText(requireContext()).apply {
            hint=getString(R.string.qmobile_search_hint); isSingleLine=true; setTextColor(foregroundColor); setHintTextColor(muted)
            imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        body.addView(field,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(8) })
        val results=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL }
        body.addView(results,LinearLayout.LayoutParams(-1,-2))
        var profiles=emptyList<ProxyEntity>()
        val searchAddress = SubscriptionAccessPolicy.canSearchServerAddress(group)
        val showAddress = SubscriptionAccessPolicy.canShowServerAddress(group)
        var filling: kotlinx.coroutines.Job?=null
        fun show() {
            filling?.cancel()
            val query=field.text.toString().trim()
            val found=if(query.isEmpty()) profiles else profiles.filter {
                it.displayName().contains(query,true) ||
                    it.displayServerDescription().contains(query,true) ||
                    (searchAddress && it.outbound.displayAddress().contains(query,true))
            }
            results.removeAllViews()
            if(found.isEmpty()) { results.addView(text(getString(R.string.qmobile_search_nothing),15f,muted).apply { setPadding(dp(4),dp(16),dp(4),dp(8)) }); return }
            // A few hundred rows keep the sheet quick; the query narrows the rest.
            fun addResult(profile: ProxyEntity) {
                val row=LinearLayout(requireContext()).apply {
                    orientation=LinearLayout.VERTICAL; background=tile(profile.id==DataStore.selectedProxy); isFocusable=true
                    setPadding(dp(16),dp(10),dp(16),dp(10)); minimumHeight=dp(56); gravity=Gravity.CENTER_VERTICAL; contentDescription=profile.displayName()
                    setOnClickListener {
                        dialog.dismiss()
                        DataStore.selectedProxy=profile.id
                        if(DataStore.serviceState.canStop) requireContext().sendBroadcast(Intent(Action.SWITCH_PROFILE).setPackage(requireContext().packageName).putExtra(Action.EXTRA_PROFILE_ID,profile.id))
                        refresh();updateState()
                    }
                    MobileFeedback.apply(this)
                }
                row.addView(text(profile.displayName(),15f).apply { setTypeface(typeface,Typeface.BOLD); maxLines=1; ellipsize=android.text.TextUtils.TruncateAt.END; setPadding(0,0,0,0) })
                // The row pads itself: text() padding on top of it made each server twice as tall.
                val searchSub = profile.displayServerDescription().ifEmpty { if (showAddress) profile.outbound.displayAddress() else "" }
                if (searchSub.isNotEmpty()) {
                    row.addView(text(searchSub,12f,muted).apply { maxLines=1; ellipsize=android.text.TextUtils.TruncateAt.END; setPadding(0,dp(2),0,0) })
                }
                results.addView(row,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(6) })
            }
            val shown=found.take(SEARCH_LIMIT)
            shown.take(FIRST_ROWS).forEach { addResult(it) }
            fun addMore() { if(found.size>SEARCH_LIMIT) results.addView(text(getString(R.string.qmobile_search_more,found.size-SEARCH_LIMIT),13f,muted).apply { setPadding(dp(4),dp(10),dp(4),0) }) }
            if(shown.size<=FIRST_ROWS) addMore()
            else filling=viewLifecycleOwner.lifecycleScope.launch {
                for(batch in shown.drop(FIRST_ROWS).chunked(ROWS_PER_FRAME)) {
                    kotlinx.coroutines.android.awaitFrame()
                    batch.forEach { addResult(it) }
                }
                addMore()
            }
        }
        field.addTextChangedListener(object: android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = show()
        })
        dialog.setContentView(androidx.core.widget.NestedScrollView(MobilePalette.scrollContext(requireContext())).apply {
            isHorizontalScrollBarEnabled=false
            clipToPadding=false
            addView(body,FrameLayout.LayoutParams(-1,-2))
        })
        dialog.behavior.state=com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        dialog.show()
        viewLifecycleOwner.lifecycleScope.launch {
            profiles=withContext(Dispatchers.IO) { ProfileManager.members(group.id).onEach { it.displayName() } }
            show()
            field.requestFocus()
        }
    }
    private fun editGroup(group: ProxyGroup, settings: Boolean) {
        startActivity(Intent(requireContext(), if(settings) GroupSettingsActivity::class.java else SubscriptionEditorActivity::class.java)
            .putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, group.id)
            .putExtra(GroupSettingsActivity.EXTRA_SETTINGS, settings))
    }
    private fun addMenu(anchor: View) {
        val popup = androidx.appcompat.widget.PopupMenu(requireContext(), anchor)
        popup.menu.add(getString(R.string.qmobile_clipboard)).setOnMenuItemClickListener { importClipboard(); true }
        popup.menu.add(getString(R.string.qmobile_qr)).setOnMenuItemClickListener { startActivity(Intent(requireContext(), ScannerActivity::class.java)); true }
        popup.menu.add(getString(R.string.qmobile_file)).setOnMenuItemClickListener { importFile.launch("*/*");true }
        popup.menu.add(getString(R.string.qmobile_manual)).setOnMenuItemClickListener { manualProfile();true }
        popup.menu.add(getString(R.string.qmobile_paste_json)).setOnMenuItemClickListener { importClipboard();true }
        popup.menu.add(getString(R.string.qmobile_copy_json)).setOnMenuItemClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val json=withContext(Dispatchers.IO) {
                    val groupsById = GroupRepo.all().associateBy { it.id }
                    val exportable = SubscriptionAccessPolicy.filterExportableProfiles(
                        SagerDatabase.proxyDao.getAll(),
                        groupsById::get,
                    )
                    if (exportable.isEmpty()) ""
                    else org.json.JSONArray().apply { exportable.forEach { put(org.json.JSONObject(it.outbound.exportToJson().toCompact())) } }.toString(2)
                }
                if (json.isBlank()) {
                    Toast.makeText(requireContext(), R.string.managed_action_blocked, Toast.LENGTH_SHORT).show()
                } else {
                    SagerNet.trySetPrimaryClip(json)
                }
            };true
        }
        popup.show()
    }
    private fun addSubscription() {
        addGroup.launch(Intent(requireContext(), SubscriptionEditorActivity::class.java))
    }
    private val addGroup = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        val id=result.data?.getLongExtra(GroupSettingsActivity.EXTRA_GROUP_ID,0L) ?: 0L
        if(result.resultCode==android.app.Activity.RESULT_OK && id>0) viewLifecycleOwner.lifecycleScope.launch {
            val group=withContext(Dispatchers.IO) { GroupRepo.get(id) }
            if(group?.isSubscription==true) SubscriptionClient.refreshGroup(id,false)
        }
    }
    private fun routingMenu(anchor: View) {
        viewLifecycleOwner.lifecycleScope.launch {
            val (routes,source)=withContext(Dispatchers.IO) { RouteManager.usable() to runCatching { app.rawline.mobile.route.RouteSource.of(GroupRepo.get(GroupRepo.currentId())) }.getOrNull() }
            if(!anchor.isAttachedToWindow) return@launch
            val popup=androidx.appcompat.widget.PopupMenu(requireContext(),anchor)
            val locked=source?.providerLocked==true
            // The provider's routing replaces the client's for this subscription: one tap switches to it and back.
            source?.provider?.let { provider ->
                popup.menu.add(0, android.view.Menu.NONE, android.view.Menu.NONE, if(locked) routeChipText(source) else provider).apply { isCheckable=true;isChecked=locked }
                    .setOnMenuItemClickListener { if(locked) openProviderRouting() else useProviderRouting(provider);true }
            }
            routes.forEach { route ->
                popup.menu.add(1, android.view.Menu.NONE, android.view.Menu.NONE, route.name).apply {
                    isCheckable=true;isChecked=!locked && route.id==DataStore.currentRouteId
                    setOnMenuItemClickListener { useClientRoute(route.id,route.name,locked);true }
                }
            }
            androidx.core.view.MenuCompat.setGroupDividerEnabled(popup.menu,true)
            popup.menu.add(2, android.view.Menu.NONE, android.view.Menu.NONE, R.string.warp_enable).apply {
                isCheckable=true;isChecked=DataStore.enableWarp
                setOnMenuItemClickListener { app.rawline.mobile.ui.route.RouteQuickSwitch.setWarpEnabled(this@MobileHomeFragment,!isChecked) { if(view!=null) refresh() };true }
            }
            popup.menu.add(2, android.view.Menu.NONE, android.view.Menu.NONE, R.string.qmobile_enable_adblock).apply {
                isCheckable=true;isChecked=DataStore.adblockEnable
                setOnMenuItemClickListener {
                    DataStore.adblockEnable = !isChecked
                    if (DataStore.serviceState.started) SagerNet.reloadService()
                    true
                }
            }
            popup.menu.add(3, android.view.Menu.NONE, android.view.Menu.NONE, R.string.settings).setOnMenuItemClickListener {
                host().openSettingsScreen(app.rawline.mobile.ui.settings.RoutingSettingsFragment::class.java.name,getString(R.string.settings_routing));true
            }
            popup.menu.add(3, android.view.Menu.NONE, android.view.Menu.NONE, R.string.xray_geo_download_title).setOnMenuItemClickListener {
                host().openSettingsScreen(app.rawline.mobile.ui.settings.XrayGeoSettingsFragment::class.java.name, getString(R.string.xray_geo_download_title));true
            }
            popup.show()
        }
    }
    private fun modeMenu(anchor: View) {
        val activeManaged = pickerGroups.firstOrNull { it.id == renderedGroupId }?.let { SubscriptionAccessPolicy.isManaged(it) } == true
        val popup=androidx.appcompat.widget.PopupMenu(requireContext(),anchor)
        app.rawline.mobile.ui.settings.ServiceModes.offered().forEach { (mode,labelRes) ->
            val enabled=!activeManaged
            val label=getString(labelRes)
            val title=if(enabled) label else android.text.SpannableString(label).apply {
                setSpan(android.text.style.ForegroundColorSpan(MobilePalette.muted),0,length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            popup.menu.add(title).apply {
                isCheckable=true;isChecked=if(activeManaged) mode==Key.MODE_VPN else DataStore.serviceMode==mode
                isEnabled=enabled
                setOnMenuItemClickListener {
                    if (activeManaged) {
                        Toast.makeText(requireContext(), R.string.managed_by_provider, Toast.LENGTH_SHORT).show()
                        return@setOnMenuItemClickListener true
                    }
                    val context=requireContext()
                    viewLifecycleOwner.lifecycleScope.launch { app.rawline.mobile.ui.settings.ServiceModes.change(context,mode) }
                    true
                }
            }
        }
        popup.show()
    }
    /** Its own popup: PopupMenu cuts long rows at half the screen, these wrap instead. */
    private fun updatesMenu(anchor: View) {
        val context=requireContext()
        val rows=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
        val content = ScrollView(MobilePalette.scrollContext(context)).apply {
            MobilePalette.showScrollIndicator(this)
            addView(rows)
        }
        val window=android.widget.PopupWindow(MobilePalette.insetPopupScroller(content),minOf(resources.displayMetrics.widthPixels-dp(32),dp(340)),ViewGroup.LayoutParams.WRAP_CONTENT,true).apply {
            setBackgroundDrawable(androidx.core.content.ContextCompat.getDrawable(context,R.drawable.bg_popup_menu))
            animationStyle=R.style.PopupMenuAnimation
            elevation=dp(8).toFloat()
        }
        fun row(title: String, checked: Boolean? = null, enabled: Boolean = true, click: () -> Unit = {}) {
            rows.addView(LinearLayout(context).apply {
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                minimumHeight=dp(48);setPadding(dp(16),dp(8),dp(12),dp(8))
                addView(text(title,15f,if(enabled) MobilePalette.text else MobilePalette.muted).apply { setPadding(0,0,dp(8),0) },LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1f))
                if(checked!=null) addView(android.widget.CheckBox(context).apply {
                    isChecked=checked;isClickable=false;isFocusable=false
                })
                if(enabled) { isClickable=true;MobileFeedback.apply(this);setOnClickListener { window.dismiss();click() } }
            })
        }
        row(getString(R.string.allow_beta_update),DataStore.allowBetaUpdate) { DataStore.allowBetaUpdate=!DataStore.allowBetaUpdate;UpdateDiscovery.refresh() }
        row(getString(R.string.update_home_auto),DataStore.updateCheckAuto) { DataStore.updateCheckAuto=!DataStore.updateCheckAuto;UpdateDiscovery.refresh() }
        row(getString(R.string.update_check)) { UpdateActivity.start(context) }
        // A found version sits right under the check, the installed one below a line.
        UpdateDiscovery.available.value?.takeIf { DataStore.updateCheckAuto }?.let { offer ->
            row(getString(R.string.update_home_banner,offer.versionName)) { UpdateActivity.start(context,offer) }
        }
        rows.addView(View(context).apply { setBackgroundColor(MobilePalette.outline) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,maxOf(1,dp(1)/2)).apply { setMargins(dp(16),dp(4),dp(16),dp(4)) })
        row(getString(R.string.update_current_version,BuildConfig.VERSION_NAME),enabled=false)
        // With the tiles at the bottom there is no room below: open upwards, as the PopupMenus there do.
        val above = tilesAtBottom()
        val maxHeight = if (above) {
            val position = IntArray(2).also { anchor.getLocationOnScreen(it) }
            val frame = android.graphics.Rect().also { anchor.getWindowVisibleDisplayFrame(it) }
            (position[1] - frame.top).coerceAtLeast(1)
        } else window.getMaxAvailableHeight(anchor).coerceAtLeast(1)
        content.measure(View.MeasureSpec.makeMeasureSpec(window.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST))
        window.height = content.measuredHeight
        window.showAsDropDown(anchor, 0, if (above) -anchor.height - window.height else 0)
    }
    private fun subscriptionsMenu(anchor: View) {
        val popup=androidx.appcompat.widget.PopupMenu(requireContext(),anchor)
        popup.menu.add(R.string.update_all_subscription).setOnMenuItemClickListener {
            viewLifecycleOwner.lifecycleScope.launch { withContext(Dispatchers.IO) { GroupRepo.all().filter { it.isSubscription }.forEach { SubscriptionClient.refreshGroup(it.id,false) } } };true
        }
        popup.menu.add(R.string.qmobile_manage_groups).setOnMenuItemClickListener { host().displayFragmentWithId(R.id.nav_group);true }
        popup.menu.add(R.string.qmobile_new_group).setOnMenuItemClickListener { addSubscription();true }
        popup.show()
    }
    private fun manualProfile() {
        val sheet=MobileSheetDialog(requireContext())
        val body=LinearLayout(requireContext()).apply {
            orientation=LinearLayout.VERTICAL;setPadding(dp(16),dp(12),dp(16),0)
            setBackgroundColor(backgroundColor)
        }
        body.addView(View(requireContext()).apply {
            background=GradientDrawable().apply { setColor(muted);cornerRadius=dp(2).toFloat() }
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        },LinearLayout.LayoutParams(dp(40),dp(4)).apply {
            gravity=Gravity.CENTER_HORIZONTAL;bottomMargin=dp(20)
        })
        body.addView(text(getString(R.string.qmobile_manual),20f).apply {
            setTypeface(typeface,Typeface.BOLD)
        },LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=dp(12) })
        val protocols=LinearLayout(requireContext()).apply {
            orientation=LinearLayout.VERTICAL;setPadding(0,0,0,dp(24))
        }
        // Nested scrolling lets the sheet consume a downward drag only at the top of the list.
        // The handle and title stay outside the scrolling content.
        body.addView(androidx.core.widget.NestedScrollView(MobilePalette.scrollContext(requireContext())).apply {
            isFillViewport=true
            addView(protocols,ViewGroup.LayoutParams(-1,-2))
        },LinearLayout.LayoutParams(-1,0,1f))
        val nativeTypes = listOf("qwdtt" to "qWDTT", "csqtt" to "CSQTT", "mrtt" to "MRTT", "wdttplus" to "TARVIS (WDTT Plus)", "freeturn" to "FreeTurn", "openflux" to "OpenFlux", "openfluxkey" to "OpenFlux Key", "olcrtc" to "olcRTC",
            "masterdns" to "MasterDNS", "cottendns" to "CottenDNS", "soar" to "Soar", "vaydns" to "VayDNS", "dnstt" to "DNSTT", "slipstream" to "SlipStream", "s3bypass" to "S3 Bypass", "aivpn" to "AIVPN", "sstp" to "SSTP", "l2tp" to "L2TP/IPsec", "ikev2" to "IKEv2")
        // Keep the same editors and localized labels as the original manual-entry menu.
        val originalTypes = listOf(
            "autoselector" to R.string.action_auto_selector,
            "socks" to R.string.action_socks,
            "http" to R.string.action_http,
            "shadowsocks" to R.string.action_shadowsocks,
            "shadowsocksr" to R.string.action_shadowsocksr,
            "vmess" to R.string.action_vmess,
            "vless" to R.string.action_vless,
            "xrayvless" to R.string.action_vless_xray,
            "trojan" to R.string.action_trojan,
            "mieru" to R.string.action_mieru,
            "naive" to R.string.action_naive,
            "hysteria" to R.string.action_hysteria,
            "tuic" to R.string.action_tuic,
            "juicity" to R.string.action_juicity,
            "shadowtls" to R.string.action_shadowtls,
            "anytls" to R.string.action_anytls,
            "trusttunnel" to R.string.action_trusttunnel,
            "snell" to R.string.action_snell,
            "ssh" to R.string.action_ssh,
            "wireguard" to R.string.action_wireguard,
            "masque" to R.string.action_masque,
            "masque-client" to R.string.action_masque_client,
            "openvpn" to R.string.action_openvpn,
            "openconnect" to R.string.action_openconnect,
            "direct" to R.string.action_direct,
            "custom" to R.string.custom_config,
            "chain" to R.string.proxy_chain,
        ).map { (type, title) -> type to getString(title) }
        for((type, title) in nativeTypes + originalTypes) {
            protocols.addView(androidx.appcompat.widget.AppCompatButton(requireContext()).apply {
                text=title;isAllCaps=false;textSize=16f;setTypeface(typeface,Typeface.BOLD)
                setTextColor(foregroundColor);background=tile();stateListAnimator=null
                supportBackgroundTintList=null
                gravity=Gravity.CENTER_VERTICAL or Gravity.START;includeFontPadding=false
                minimumHeight=dp(48);setPadding(dp(12),dp(8),dp(12),dp(8))
                MobileFeedback.apply(this)
                setOnClickListener {
                    isEnabled=false
                    sheet.dismiss()
                    viewLifecycleOwner.lifecycleScope.launch {
                        val target=withContext(Dispatchers.IO) { SubscribeFlows.targetGroupId() }
                        startActivity(Intent(requireContext(),app.rawline.mobile.ui.profile.settingsActivityFor(type))
                            .putExtra("qmobileProfileType",type).putExtra("qmobileGroupId",target))
                    }
                }
            },LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=dp(8) })
        }
        sheet.setContentView(body,ViewGroup.LayoutParams(-1,(resources.displayMetrics.heightPixels*.9f).toInt()))
        sheet.setOnShowListener {
            val panel=sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            val available=(panel?.parent as? View)?.height?.takeIf { it>0 }
                ?: resources.displayMetrics.heightPixels
            body.layoutParams=body.layoutParams.apply { height=(available*.9f).toInt() }
            sheet.behavior.apply {
                skipCollapsed=true
                state=com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
            }
        }
        sheet.show()
    }
}
