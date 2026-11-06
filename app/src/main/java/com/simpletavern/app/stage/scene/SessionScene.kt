package com.simpletavern.app.stage.scene

import android.opengl.Matrix
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.LightManager
import com.google.android.filament.Scene
import com.google.android.filament.TextureSampler
import com.simpletavern.app.stage.session.CardStats
import com.simpletavern.app.stage.session.StageCard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.tan

/**
 * A session as the vertical flip column (scene-spec §9–12, dev-plan stages 2 and 3).
 *
 * [ColumnLayout] gives every card's pose from the reading position, which moves on a spring: the finger drags
 * it directly, and a release flings it to a whole card. Only the cards near the reading position are drawn one
 * by one (a pool of bodies reassigned as it moves); everything beyond is tight and drawn as two solid blocks,
 * the older cards face down above, the newer ones face up below (scene-spec §20). Below the newest card lies the
 * deck of blank cards, back up.
 *
 * Writing (scene-spec §10): at the newest card, pushing on up draws the top blank card off the deck, its near
 * edge pinched and bent up as in the opening shot, and lifts it onto the reading slot; past [DRAW_AT] of the way
 * (or flicked) it stands as the input card, otherwise it falls back. The reading position runs one past the
 * newest message while the input card is out, so the newest message turns up into the older stack as the blank
 * rises. The text field itself is the foreground's (see [inputWindow]); flicking the input card on up sends it.
 * A reply that arrives is drawn off the deck the same way.
 *
 * Versions (scene-spec §11): the versions of a message are a real stack, the one showing on top and the others
 * fanned out behind it, one corner each, every one printed with its own text. Swiping left slides the top card
 * off and tucks it in at the back, and the next one comes up from under it; swiping right pulls the backmost
 * out and lays it on top. On the newest reply's last version, the card under the top one is a new, blank one:
 * swiping to it writes a new version.
 *
 * The camera is the preview's session rig: a wide lens at eye level with the reading slot, close enough that the
 * card fills about half the screen height, so the neighbours show above and below in perspective.
 *
 * Arriving (scene-spec §6) and leaving (§18): [arrive] runs 0 → 1 as the session rises from its deck lying on
 * the floor at the origin, and back down to put it away. At 0 every card lies in that deck, back up, at its
 * place in it (oldest on top, blanks at the bottom, squeezed to the deck's thickness on the floor, [deckCards]).
 * First the whole deck lifts off the floor high into the air ([LIFT], over half a metre), the camera following
 * it more slowly, so the floor falls away below; then it opens: the older stack flies up first, then the cards
 * near the newest one by one, the newest turning to face the camera last, at the same moment the camera, coming
 * round from the floor's view, reaches eye level. The blanks, the bottom of the deck, stay in the air until
 * the newest card leaves them and go under it with it. The session stands up there. Put away, the same runs
 * backwards: the column closes back into the deck in the air, newest first, and only then does the deck go down.
 *
 * Full-screen reading draws its text on the screen itself, through [overlay], once the camera has closed in:
 * a texture, however fine, is resampled on its way to the screen. The card shows plain paper under it.
 */
class SessionScene(
    private val engine: Engine,
    private val scene: Scene,
    private val camera: Camera,
    kit: CardKit,
    /** The faces of the card held in the hand: 「收牌」, and 「停止」 while a reply is being written. */
    private val hands: List<CardSide>,
    /** First reading position; the newest card when null. */
    private val start: Float? = null,
) {
    /** What a card's face shows; equal orders print the same face. No [markdown] prints no body. */
    /** [scale] is the body type size it was ordered at (the reader's setting), so a change of it prints again. */
    data class FaceOrder(val number: Int, val suit: CardPrint.Suit, val markdown: String?, val scroll: Float, val hint: String? = null, val scale: Float = CardPrint.textScale)

    private val sampler = kit.sampler
    private val blank = kit.blank
    private val faces = FacePool<FaceOrder>(engine, kit.finish, kit.blank, FACE_SLOTS) {
        CardPrint.faceArt(it.number, it.suit, it.markdown, it.scroll, it.hint)
    }
    // The floating cards throw no shadow: with the key light in front and the stacks set back behind the reading
    // slot, the standing card would lay a large hard shadow across the card below it. They may bend (drawn off
    // the deck), so their culling box allows for it.
    private val bodies = List(WINDOW * 2 + 2) {
        CardBody(engine, kit.mesh, kit.cardMaterial, kit.edgeMaterial, bends = true).also { it.print(kit.blank, kit.back, sampler); it.castsShadow = false }
    }
    private val older = CardBody(engine, kit.mesh, kit.cardMaterial, kit.edgeMaterial, maxCards = MAX_BLOCK).also { it.print(kit.blank, kit.back, sampler) }
    private val newer = CardBody(engine, kit.mesh, kit.cardMaterial, kit.edgeMaterial, maxCards = MAX_BLOCK).also { it.print(kit.blank, kit.back, sampler) }
    /** The blank cards, back up, below the newest card. */
    private val deck = CardBody(engine, kit.mesh, kit.cardMaterial, kit.edgeMaterial, cards = DECK_CARDS).also { it.print(kit.blank, kit.back, sampler) }
    /** The other versions of the card being read, fanned out behind it, and their faces (by version). */
    private val fan = List(FAN_BODIES) {
        CardBody(engine, kit.mesh, kit.cardMaterial, kit.edgeMaterial).also { it.print(kit.blank, kit.back, sampler); it.castsShadow = false }
    }
    private val fanFaces = FacePool<FaceOrder>(engine, kit.finish, kit.blank, FAN_FACES) {
        CardPrint.faceArt(it.number, it.suit, it.markdown, it.scroll, it.hint)
    }
    /** The card whose stack of versions shows (the one being read). */
    private var stackK = -1
    private val shown = HashSet<Int>()

    /**
     * The hand (scene-spec §1), for now one card: a card held up at the bottom of the screen, attached to the
     * camera, shown small and leaning back, with only its top above the screen edge.
     */
    private val handCard = CardBody(engine, kit.mesh, kit.cardMaterial, kit.edgeMaterial).also {
        it.print(hands[0], kit.back, sampler); it.castsShadow = false
    }

    /**
     * A soft fill from the side, below the camera, tilted up at the nearest older card: that card lies face down
     * above the reading slot, turned away from the key light, and would otherwise read only by the environment.
     * It comes from the side because the cards only ever turn about X: their mirror reflection of a light off to
     * one side always goes off to the other side, so no card catches it as a glare spot while it turns (a fill
     * near the camera showed one on the phone). No shadows; the soft-edged cone keeps it a glow.
     */
    private val fill: Int = com.google.android.filament.EntityManager.get().create().also {
        LightManager.Builder(LightManager.Type.SPOT)
            .color(1.0f, 0.95f, 0.88f)
            .intensityCandela(FILL_CANDELA)
            .spotLightCone(0.1f, 0.5f)
            .falloff(5f)
            .castShadows(false)
            .build(engine, it)
        scene.addEntity(it)
    }

    /** Whether the fill is on (a HUD switch, to see what it costs on the phone). */
    var fillOn = true
        set(value) {
            if (field == value) return
            field = value
            if (value) scene.addEntity(fill) else scene.remove(fill)
        }

    // --- cards ---------------------------------------------------------------------------------------------
    private var cards: List<StageCard> = emptyList()
    private val count get() = cards.size
    /** The input card is out: being drawn, standing, or falling back. It is the item after the newest card. */
    private var inputOn = false
    private val inputIndex get() = count
    private val items get() = count + if (inputOn) 1 else 0
    /** A card that arrived (a reply) being drawn off the deck onto the reading slot, or -1. */
    private var drawing = -1
    /** Sent: the cards that arrive next are drawn whatever the reading position. */
    private var sent = false
    private var placed = false
    /** A reply is being written: the hand offers 「停止」 and no card can be drawn. */
    var generating = false

    /** The draft on the input card, printed on it while the text field is not over it. */
    var draft: String = ""

    /** Takes the column's cards: oldest first, the reply being written last. */
    fun setCards(list: List<StageCard>) {
        val old = cards
        if (list === old) return
        val atNewest = old.isEmpty() || !inputOn && position.target >= old.lastIndex - 0.01f
        // A card that stops being written stays read to its end, where it showed while it was written.
        for ((i, c) in list.withIndex()) if (old.getOrNull(i)?.live == true && !c.live) readTo[i] = Float.MAX_VALUE
        cards = list
        if (!placed && list.isNotEmpty()) {
            placed = true
            val s = (start ?: list.lastIndex.toFloat()).coerceIn(0f, list.lastIndex.toFloat())
            position.value = s; position.target = s
            if (s > list.lastIndex) inputOn = true
            return
        }
        if (list.size > old.size && (sent || atNewest)) {
            val newest = list.lastIndex
            if (list[newest].live) drawing = newest
            position.target = newest.toFloat()
            sent = false
        }
        if (position.target > list.lastIndex + if (inputOn) 1 else 0) position.target = max(0, list.lastIndex).toFloat()
    }

    /** What card [i] shows (see [FaceOrder]): the version on top of its stack, where it was read to. */
    private fun orderOf(i: Int): FaceOrder? {
        if (i == inputIndex && inputOn) return FaceOrder(nextNumber(), CardPrint.Suit.USER, null, 0f, INPUT_HINT)
        val c = cards.getOrNull(i) ?: return null
        val v = shownVersion(i)
        return FaceOrder(c.number, c.suit, faceText(i, v), if (writtenNow(i, v)) Float.MAX_VALUE else readTo[i] ?: 0f, hintOf(i, v))
    }

    /** Small print under a card's window: where its context starts, its files and a reply's figures, or that it is thinking. */
    private fun hintOf(k: Int, v: Int): String? {
        val c = cards.getOrNull(k) ?: return null
        if (writtenNow(k, v)) return if (c.thinking) "思考中" else null
        // Reading full screen the card shows bare paper, and a long line would stick out past it.
        if (wantFull && k == textCard) return null
        if (canRetry(k)) return RETRY_HINT
        val figures = if (c.suit == CardPrint.Suit.CHARACTER) CardStats.line(c.usages.getOrNull(v), reasoningOf(k, v), c.texts.getOrNull(v).orEmpty()) else null
        // Files belong to the version showing; another version's are not known here.
        val files = if (v == c.version) c.attachments.size else 0
        val parts = listOfNotNull(
            "上下文从这里起".takeIf { c.contextStart },
            when {
                files > 0 && figures == null && !c.contextStart -> "附件 $files 个 · 长按查看"
                files > 0 -> "附件 $files 个"
                else -> null
            },
            figures,
        )
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /** The reasoning of version [v] of card [k] (blank when there was none). */
    private fun reasoningOf(k: Int, v: Int): String = cards.getOrNull(k)?.reasonings?.getOrNull(v).orEmpty()

    /** What version [v] of card [k] shows in its stack: from the top, or where a version being written has got to. */
    private fun fanOrder(k: Int, v: Int): FaceOrder? {
        val c = cards.getOrNull(k) ?: return null
        return FaceOrder(c.number, c.suit, faceText(k, v), if (writtenNow(k, v)) Float.MAX_VALUE else 0f, hintOf(k, v))
    }

    /** The version of card [i] on top of its stack: the one the session shows, unless a swipe has run ahead of it. */
    private fun shownVersion(i: Int): Int = shownOver[i] ?: cards.getOrNull(i)?.version ?: 0

    /** Version [v] of card [k] is the one being written. */
    private fun writtenNow(k: Int, v: Int) = cards.getOrNull(k)?.let { it.live && v == it.version } == true

    /** The text of version [v] of card [k]; null for a new version not begun. */
    private fun textOf(k: Int, v: Int): String? {
        val c = cards.getOrNull(k) ?: return null
        return c.display(v, opened[c.number].orEmpty())
    }

    /**
     * What the face of version [v] of card [k] prints: its text, or [THINKING] before a reply has any.
     */
    private fun faceText(k: Int, v: Int): String {
        val t = textOf(k, v) ?: return THINKING
        return when {
            t.isNotBlank() -> t
            writtenNow(k, v) -> THINKING
            v == cards[k].version && cards[k].attachments.isNotEmpty() -> "*（${cards[k].attachments.size} 个附件）*"
            else -> t
        }
    }

    /** Card [k]'s text can be read in place (scrolled, read full screen): a message at rest, not one being written. */
    private fun readable(k: Int): Boolean = k < count && textOf(k, shownVersion(k)) != null && !writtenNow(k, shownVersion(k))

    /** Changes whenever what card [k] shows on top changes. */
    private fun textStampOf(k: Int): Int {
        val c = cards.getOrNull(k) ?: return 0
        val v = shownVersion(k)
        return java.util.Objects.hash(textOf(k, v), writtenNow(k, v), c.number, CardPrint.textScale)
    }

    private fun nextNumber() = (cards.lastOrNull()?.number ?: 0) + 1

    private val layout = ColumnLayout()
    private val deckLayout = ColumnLayout()
    private val position = Spring(0f, omega = 15f, zeta = 0.86f)
    private val activity = Spring(0f, omega = 6f, zeta = 1f)
    private var dragging = false
    private var dragStart = 0f
    private var dragTotal = 0f
    /** How far the session has risen from its deck on the floor (see the class comment); 1 laid out. */
    var arrive = 1f
    /** How thick the deck lay on the floor, in cards (see [TableScene.cardsAt]). */
    var deckCards = 40
    /** Height of the reading slot this frame: the column stands where the deck was lifted to ([lifted]). */
    private var slotY = HOLD_Y
    // The window of single cards this frame, for the order they fly in.
    private var arriveLo = 0
    private var arriveHi = 0

    /** Freeze the reading position, and the text scroll of the card being read, for screenshots. */
    var frozen: Float? = null
    var frozenScroll: Float? = null
    /** Freezes how far full-screen reading has closed in (0..1), once its strip is ready, for screenshots. */
    var frozenFull: Float? = null
    /** Freezes a version swipe of the card being read this far through (0..1; negative swipes right), for screenshots. */
    var frozenSwing: Float? = null

    private var aspect = 0.45f
    private var heightPx = 2000f
    private var widthPx = 900f
    private val m = FloatArray(16)
    private val base = FloatArray(16)
    private var time = 0f

    // Text of the card being read (scene-spec §12). Once the column comes to rest on a card its body is printed as
    // a strip for the card's window, and scrolling moves a uniform; full-screen reading adds a second strip laid
    // out for the full-screen window and crossfades to it while the camera closes in. Both belong to the card
    // being read and are dropped when the column moves to another; where each card was scrolled to is kept.
    // The input card's draft is a strip too, so it shows the moment the text field leaves it.
    private val stripPainter = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "stage-strip") }
    private enum class Kind { NORMAL, FULL, DRAFT }
    private class Painted(val index: Int, val stamp: Int, val kind: Kind, val strip: CardPrint.Strip)
    private val stripDone = java.util.concurrent.ConcurrentLinkedQueue<Painted>()
    @Volatile private var textCard = -1
    private var textStamp = 0
    private var normalAsked = false
    private var fullAsked = false
    private var normal: TextLayer? = null
    private var fullText: TextLayer? = null
    private var draftLayer: TextLayer? = null
    private var draftPainted: String? = null
    private var draftBusy = false
    /**
     * How far each card was scrolled, so a card read earlier opens where it was left (its layout never changes).
     * Its face is printed scrolled there too ([orderOf]); until that face is up, the card keeps its strip in
     * [lingering], so it never shows its top in between, turning away or coming back.
     */
    private val readTo = HashMap<Int, Float>()
    private val lingering = LinkedHashMap<Int, TextLayer>()
    private var scrollVelocity = 0f
    private var scrolling = false
    @Volatile private var closed = false

    init {
        faces.orderOf = ::orderOf
        fanFaces.orderOf = { v -> fanOrder(stackK, v) }
    }

    /** Full-screen reading: [full] eases 0 → 1 as the camera closes in. */
    private val full = Spring(0f, omega = 9f, zeta = 0.92f)
    private var wantFull = false
    private val _fullScreen = MutableStateFlow(false)
    /** Whether full-screen reading is on (or on its way), for the foreground to make way. */
    val fullScreen: StateFlow<Boolean> = _fullScreen
    /** Full-screen text as the foreground draws it at the screen's own resolution. */
    val overlay = FullOverlay()
    /** Which boxes (a reply's reasoning and tool calls) are open, per card number. */
    private val opened = HashMap<Int, Set<Int>>()

    /**
     * A tap at ([x], [y]) on the text being read: opens or shuts the box there, reprinting the text where it is.
     * False if there is no box there.
     */
    fun tapProcess(x: Float, y: Float): Boolean {
        if (dragging || arrive < 1f || textCard < 0 || scrolling) return false
        val layer = (if (wantFull) fullText else normal) ?: return false
        val window = if (wantFull) CardPrint.FULL else CardPrint.BODY
        val top = sy(window.v0); val bottom = sy(window.v1)
        if (y !in top..bottom || x !in sx(window.u0)..sx(window.u1)) return false
        val id = layer.strip.processAt((y - top) / (bottom - top) * window.h + layer.scroll) ?: return false
        val c = cards.getOrNull(textCard) ?: return false
        val now = opened[c.number].orEmpty()
        opened[c.number] = if (id in now) now - id else now + id
        normal?.let { readTo[textCard] = it.scroll }
        scrollVelocity = 0f
        textStamp = textStampOf(textCard)
        paintStrip(textCard, Kind.NORMAL)
        if (wantFull) paintStrip(textCard, Kind.FULL)
        return true
    }

    // Writing: where the text field goes, and the keyboard.
    private val _writing = MutableStateFlow(false)
    /** The input card stands on the reading slot, at rest: the foreground lays the text field over it. */
    val writing: StateFlow<Boolean> = _writing
    private val _inputOut = MutableStateFlow(false)
    /** The input card is out at all (the foreground keeps the keyboard only while it is). */
    val inputOut: StateFlow<Boolean> = _inputOut
    private val _inputWindow = MutableStateFlow(FloatArray(5))
    /** The input card's text window on screen while [writing]: left, top, right, bottom (px), and px per face unit. */
    val inputWindow: StateFlow<FloatArray> = _inputWindow
    private var keyboardPx = 0f
    /** How far the camera is lowered for the keyboard, in screen pixels at the reading slot. */
    private val lowered = Spring(0f, omega = 14f, zeta = 1f)
    /** Asked when the input card is flicked on up: send the draft. */
    var onSend: (() -> Unit)? = null

    // Versions: the stack of the card being read. A swipe moves [stackP] 0 → 1: up to ½ the mover slides off the
    // side (the top card going left, or the backmost coming out on the right), from ½ it comes back in on the
    // other side of the stack, while the rest move one place up or down. The finger drives the first half.
    private var swinging = false
    private var swingHeld = false
    private var swingCard = -1
    private var swingPx = 0f
    /** +1 swiping left (the next version comes up), −1 right (the backmost comes on top), 0 neither. */
    private var stackDir = 0
    private val stackP = Spring(0f, omega = 11f, zeta = 1f)
    /** Sideways stretch of a card swiped where it has no version. */
    private val stretch = Spring(0f, omega = 16f, zeta = 0.9f)
    /** The version on top when the swipe began, the one it brings up, and the stack as it was (versions, new one). */
    private var swingFrom = 0
    private var swingTarget = -1
    private var swingVersions = 1
    /** The version a swipe left on top, until the session shows it (and for a swipe under way, the one it started from). */
    private val shownOver = HashMap<Int, Int>()
    private val shownSince = HashMap<Int, Float>()
    private val spread = Spring(0f, omega = 10f, zeta = 0.8f)

    // The camera this frame: lens and distance, which full-screen reading changes, and the keyboard's drop.
    private var fovNow = FOV
    /** The lens the camera has this frame: [fovNow], or on its way there from the floor's while arriving. */
    private var fovCam = FOV
    private val camModel = FloatArray(16)
    private var distNow = 1.6f
    private var dropNow = 0f

    val reading: Float get() = position.value

    fun resize(width: Int, height: Int) {
        aspect = width.toFloat() / height.coerceAtLeast(1)
        heightPx = height.toFloat()
        widthPx = width.toFloat()
    }

    /** The keyboard covers the bottom [px] of the screen (0 when it is down). */
    fun keyboard(px: Float) { keyboardPx = px }

    // --- finger --------------------------------------------------------------------------------------------
    private fun tanHalf(fov: Float) = tan(fov / 2 * PI.toFloat() / 180)

    /** The reading card's height on screen, in pixels. */
    private fun cardPx(): Float = heightPx * Card.H / (2 * distNow * tanHalf(fovNow))

    /** World units per screen pixel at the reading slot. */
    private fun worldPerPx(): Float = 2 * distNow * tanHalf(fovNow) / heightPx

    /** Screen pixels the finger moves for one card, as in the preview: about half a card's projected height. */
    private fun pxPerCard(): Float = cardPx() * 0.52f

    private fun canDraw() = !generating && count > 0 && !wantFull && full.value == 0f

    fun dragStart() {
        if (full.value > 0f || wantFull || swinging || arrive < 1f) return
        dragging = true; dragStart = position.value; dragTotal = 0f
    }

    /** Finger moved [dyPx] down: down goes back to older cards, up towards the newest, and on up draws a card. */
    fun dragBy(dyPx: Float) {
        if (!dragging) return
        dragTotal += dyPx
        var s = dragStart - dragTotal / pxPerCard()
        val last = (count - 1).toFloat()
        if (!inputOn && s > last && dragStart >= last - 0.5f && canDraw()) inputOn = true
        val top = if (inputOn) inputIndex.toFloat() else last
        if (s > top) s = top + (s - top) * 0.28f
        if (s < 0f) s *= 0.28f
        position.value = s; position.target = s; position.velocity = 0f
    }

    /** Released moving [vyPx] pixels a second downwards: carries on and settles on a whole card. */
    fun release(vyPx: Float) {
        if (!dragging) return
        dragging = false
        val v = -vyPx / pxPerCard()
        val s = position.value
        val last = (count - 1).toFloat()
        position.velocity = v * 0.6f
        position.target = when {
            // Pushed on up past the input card, or flicked up off it: send it. The column then moves on to the
            // reply by itself.
            inputOn && (s > inputIndex + SEND_AT || s > inputIndex + 0.02f && v > SEND_FLICK) && draft.isNotBlank() -> {
                position.velocity = 0f
                onSend?.invoke()
                // Sent: the new cards have set the target (the reply); not sent: the input card stays.
                if (inputOn) inputIndex.toFloat() else position.target
            }
            // Drawing the input card: it stands if drawn far enough or flicked up, else it falls back. A flick
            // only decides which; it does not throw the card past the slot.
            inputOn && s > last -> {
                position.velocity = position.velocity.coerceIn(-2f, 1f)
                if ((s - last > DRAW_AT && v > -1.5f) || v > 2.5f) inputIndex.toFloat() else last
            }
            else -> {
                // A flick carries further the faster it is, so a long session can be crossed in a few strokes;
                // it never carries into the input card.
                val carry = v * (FLING_TIME + abs(v) * FLING_GROWTH)
                (s + carry).roundToInt().coerceIn(0, max(0, count - 1)).toFloat()
            }
        }
    }

    /** The column moves to card [index] (a search hit), out of full-screen reading; the input card goes on its own as it passes. */
    fun goTo(index: Int) {
        if (count == 0 || dragging) return
        if (wantFull) leaveFull()
        position.target = index.coerceIn(0, count - 1).toFloat()
    }

    /** The draft went off as a message: the input card becomes it, and the reply is drawn after it. */
    fun sent() {
        // The draft strip stays on the card until its face is printed with the message.
        draftLayer?.let { d -> lingering.remove(inputIndex)?.let { engine.destroyTexture(it.texture) }; d.scroll = d.maxScroll; lingering[inputIndex] = d }
        draftLayer = null; draftPainted = null
        readTo[inputIndex] = Float.MAX_VALUE
        inputOn = false
        sent = true
        draft = ""
    }

    // --- text in the card being read ------------------------------------------------------------------------
    private fun current() = position.value.roundToInt().coerceIn(0, max(0, items - 1))

    private fun settled() = !dragging && abs(position.velocity) < 1f

    /** The layer the finger scrolls: the full-screen one while reading full screen. */
    private fun active(): TextLayer? = if (wantFull) fullText else normal

    /** Projects card-face coordinates ([u], [v] in 0..1, v down) of the reading card to the screen. */
    private fun sx(u: Float) = widthPx / 2 * (1 + ((u - 0.5f) * Card.W) / (distNow * tanHalf(fovNow) * aspect))
    private fun sy(v: Float) = heightPx / 2 * (1 - ((0.5f - v) * Card.H + dropNow) / (distNow * tanHalf(fovNow)))

    /** Whether a drag from ([x], [y]) scrolls text: anywhere when reading full screen, else on the window of the
     *  card being read when its text overflows. */
    fun textHit(x: Float, y: Float): Boolean {
        if (wantFull) return fullText != null
        val t = normal ?: return false
        if (!t.strip.overflows || textCard != current() || abs(position.value - textCard) > 0.1f) return false
        val w = t.window
        return x in sx(w.u0)..sx(w.u1) && y in sy(w.v0)..sy(w.v1)
    }

    /**
     * The message card a long press at ([x], [y]) is on: the one being read, standing at rest on the slot. Null
     * anywhere else: off the card, the input card, a column still moving, full-screen reading, arriving.
     */
    fun heldCard(x: Float, y: Float): Int? {
        if (wantFull || dragging || arrive < 1f || cards.isEmpty()) return null
        val k = current()
        if (k >= count || inputOn && k == inputIndex || abs(position.value - k) > 0.05f) return null
        return k.takeIf { x in sx(0f)..sx(1f) && y in sy(0f)..sy(1f) }
    }

    /** Whether ([x], [y]) is on the card being read (where a double tap toggles full-screen reading). */
    fun cardHit(x: Float, y: Float): Boolean = wantFull || (x in sx(0f)..sx(1f) && y in sy(0f)..sy(1f))

    /** Preview units of the face per screen pixel, for the card being read. */
    private fun unitsPerPx(): Float = 1072f / cardPx()

    fun textDragStart() { scrolling = true; scrollVelocity = 0f }

    /** Finger moved [dyPx] down: the text follows it, stretching a little past either end. */
    fun textDragBy(dyPx: Float) {
        val t = active() ?: return
        var d = -dyPx * unitsPerPx()
        if (t.scroll < 0f || t.scroll > t.maxScroll) d *= 0.35f
        t.scroll += d
    }

    fun textRelease(vyPx: Float) {
        scrolling = false
        scrollVelocity = -vyPx * unitsPerPx()
    }

    /** Double tap on the card being read: full-screen reading on or off. */
    fun toggleFull() { if (wantFull) leaveFull() else enterFull() }

    /** Whether the back gesture would leave full-screen reading or put the input card back (not the session away). */
    val backPending get() = wantFull || inputOn

    /** Back gesture: leaves full-screen reading, or puts the input card back; false when there was neither. */
    fun back(): Boolean {
        if (wantFull) { leaveFull(); return true }
        if (inputOn) { position.target = (count - 1).toFloat(); return true }
        return false
    }

    private fun enterFull() {
        val k = current()
        // Only a message at rest on the slot: not the input card, not a reply being written.
        if (dragging || arrive < 1f || abs(position.value - k) > 0.05f || inputOn && k == inputIndex || !readable(k)) return
        wantFull = true
        _fullScreen.value = true
        scrollVelocity = 0f
        // The camera moves once the full-screen strip is ready (see updateText), so the text never reflows on screen.
    }

    private fun leaveFull() {
        wantFull = false
        _fullScreen.value = false
        scrollVelocity = 0f
        val f = fullText; val n = normal
        if (f != null && n != null) n.scroll = n.strip.scrollLike(f.strip, f.scroll)
    }

    // --- versions --------------------------------------------------------------------------------------------
    /** A sideways drag from ([x], [y]): starts swiping the card being read if it is at rest there. */
    fun swingStart(x: Float, y: Float): Boolean {
        val k = current()
        val c = cards.getOrNull(k) ?: return false
        if (swinging || dragging || wantFull || inputOn || generating || c.live || arrive < 1f || abs(position.value - k) > 0.05f || !cardHit(x, y)) return false
        swinging = true; swingHeld = true; swingCard = k; swingPx = 0f; stackDir = 0
        swingFrom = shownVersion(k)
        swingVersions = max(c.versions, swingFrom + 1)
        swingTarget = -1
        return true
    }

    /** The player's message at the end got no reply (it failed or was stopped): swiping it left asks again. */
    private fun canRetry(k: Int): Boolean {
        val c = cards.getOrNull(k) ?: return false
        return k == count - 1 && c.suit == CardPrint.Suit.USER && !c.live && !generating
    }

    /** Asked when the player's unanswered message is swiped left: ask for its reply again (false: it could not). */
    var onRetry: (() -> Boolean)? = null

    /** The newest reply on its last version: the card under it is a new one, to be written. */
    private fun canRewrite(k: Int): Boolean {
        val c = cards.getOrNull(k) ?: return false
        return k == count - 1 && c.suit == CardPrint.Suit.CHARACTER && !c.live && !generating && shownVersion(k) == c.versions - 1
    }

    /** The version a swipe the [dir] way (+1 left, −1 right) brings on top of the swiped card, or −1 for none. */
    private fun targetFor(dir: Int): Int {
        val n = swingVersions
        return when {
            dir > 0 && canRewrite(swingCard) -> n
            // Left on an unanswered message asks for its reply: no version comes up, the card only stretches.
            dir > 0 && canRetry(swingCard) -> -1
            n < 2 -> -1
            else -> ((swingFrom + dir) % n + n) % n
        }
    }

    /** The card being swiped. */
    val swingIndex: Int get() = swingCard

    /** Finger moved [dxPx] right. */
    fun swingBy(dxPx: Float) {
        if (!swinging || !swingHeld) return
        swingPx += dxPx
        val dir = if (swingPx < 0) 1 else -1
        val t = targetFor(dir)
        if (t >= 0) {
            stackDir = dir; swingTarget = t
            stackP.value = 0.5f * min(0.96f, abs(swingPx) * worldPerPx() / SWING_OUT); stackP.target = stackP.value; stackP.velocity = 0f
            stretch.value = 0f; stretch.target = 0f
        } else {
            // No version that way: the card only stretches.
            stackDir = 0; swingTarget = -1; stackP.value = 0f; stackP.target = 0f
            stretch.value = swingPx * worldPerPx() * 0.25f; stretch.target = stretch.value; stretch.velocity = 0f
        }
    }

    /** Released moving [vxPx] a second rightwards: the version it brings on top, or −1 for none. */
    fun swingRelease(vxPx: Float): Int {
        if (!swinging || !swingHeld) return -1
        swingHeld = false
        stretch.target = 0f
        val far = abs(swingPx) > cardPx() * Card.W / Card.H * 0.22f || abs(vxPx) > 1400f && sign(vxPx) == sign(swingPx)
        if (stackDir == 0 && far && swingPx < 0f && canRetry(swingCard) && onRetry?.invoke() == true) {
            // The reply is drawn off the deck as one that was sent for.
            sent = true
            stackP.target = 0f; return -1
        }
        if (stackDir == 0 || !far) { stackP.target = 0f; return -1 }
        // The stack keeps showing the version it started from until the swipe is through.
        shownOver[swingCard] = swingFrom
        stackP.target = 1f
        return swingTarget
    }

    /** The version could not be changed after all: the stack goes back as it was. */
    fun swingBack() {
        if (stackDir == 0) return
        stackP.target = 0f
    }

    private fun updateSwing(dt: Float) {
        frozenSwing?.let { f ->
            val k = current()
            if (!swinging && !dragging && abs(position.value - k) < 0.01f && cards.getOrNull(k)?.live == false) {
                swinging = true; swingHeld = true; swingCard = k
                swingFrom = shownVersion(k); swingVersions = max(cards[k].versions, swingFrom + 1)
            }
            if (swinging) {
                val dir = if (f >= 0f) 1 else -1
                val t = targetFor(dir)
                if (t >= 0) { stackDir = dir; swingTarget = t; stackP.value = abs(f); stackP.target = abs(f); stackP.velocity = 0f }
            }
            return
        }
        stackP.advance(dt)
        stretch.advance(dt)
        val k = swingCard
        if (swinging && !swingHeld) {
            if (stackDir != 0 && stackP.target >= 1f && stackP.value > 0.995f) {
                // Through: the version brought up is on top now, read from its start.
                shownOver[k] = swingTarget; shownSince[k] = time
                readTo.remove(k)
                endSwing()
            } else if (stackDir != 0 && stackP.target <= 0f && stackP.value < 0.004f) {
                shownOver.remove(k)
                endSwing()
            } else if (stackDir == 0 && abs(stretch.value) < 0.002f && abs(stretch.velocity) < 0.01f) {
                endSwing()
            }
        }
        // A version run ahead of the session goes once the session shows it (or gives up on it).
        val it = shownOver.entries.iterator()
        while (it.hasNext()) {
            val (i, v) = it.next()
            if (swinging && i == k) continue
            val c = cards.getOrNull(i)
            // A new version that failed before it was saved is gone: the card goes back to what it shows, not after a wait.
            val gone = c != null && !c.live && v >= c.versions && time - (shownSince[i] ?: 0f) > 0.3f
            if (c?.version == v || gone || time - (shownSince[i] ?: 0f) > 6f) { it.remove(); shownSince.remove(i) }
        }
    }

    private fun endSwing() {
        stackDir = 0; swinging = false
        stackP.value = 0f; stackP.target = 0f; stackP.velocity = 0f
        stretch.value = 0f; stretch.target = 0f; stretch.velocity = 0f
    }

    // --- text ------------------------------------------------------------------------------------------------
    private fun updateText(dt: Float, k: Int) {
        // The card being read: a message at rest on the slot (not one being written, not the input card).
        val want = if (readable(k)) k else -1
        if (want != textCard || want >= 0 && textStampOf(want) != textStamp) dropText(want)
        if (!normalAsked && textCard >= 0 && settled()) {
            normalAsked = true
            paintStrip(textCard, Kind.NORMAL)
        }
        if (wantFull && !fullAsked && normal != null) {
            fullAsked = true
            paintStrip(textCard, Kind.FULL)
        }
        if (inputOn && draft != draftPainted && !draftBusy) {
            draftBusy = true
            val text = draft
            draftPainted = text
            stripPainter.execute { if (!closed) stripDone.add(Painted(-1, 0, Kind.DRAFT, CardPrint.bodyStrip(text.ifEmpty { " " }))) }
        }
        while (true) {
            val p = stripDone.poll() ?: break
            if (p.kind == Kind.DRAFT) {
                draftBusy = false
                if (closed || !inputOn) { p.strip.bitmap.recycle(); continue }
                val layer = TextLayer(uploadTexture(engine, p.strip.bitmap, srgb = true), p.strip.height, p.strip.window, p.strip)
                p.strip.bitmap.recycle()
                layer.scroll = layer.maxScroll
                draftLayer?.let { old -> for (b in bodies) b.showText(null, null, 0f, blank, sampler); engine.destroyTexture(old.texture) }
                draftLayer = layer
                continue
            }
            if (p.index != textCard || p.stamp != textStamp || closed) { p.strip.bitmap.recycle(); continue }
            val layer = TextLayer(uploadTexture(engine, p.strip.bitmap, srgb = true), p.strip.height, p.strip.window, p.strip)
            p.strip.bitmap.recycle()
            if (p.kind == Kind.FULL) {
                val before = fullText
                before?.let { old -> for (b in bodies) b.showText(null, null, 0f, blank, sampler); engine.destroyTexture(old.texture) }
                fullText = layer
                // Reprinted (a box opened or shut): the text above it did not move, so it stays where it was read to.
                if (before != null) layer.scroll = before.scroll.coerceIn(0f, layer.maxScroll)
                else normal?.let { n -> layer.scroll = layer.strip.scrollLike(n.strip, n.scroll) }
            } else {
                val before = normal
                before?.let { old -> for (b in bodies) b.showText(null, null, 0f, blank, sampler); engine.destroyTexture(old.texture) }
                normal = layer
                layer.scroll = (before?.scroll ?: readTo[p.index] ?: 0f).coerceIn(0f, layer.maxScroll)
            }
        }
        if (!inputOn && draftLayer != null) {
            for (b in bodies) b.showText(null, null, 0f, blank, sampler)
            draftLayer?.let { engine.destroyTexture(it.texture) }
            draftLayer = null; draftPainted = null
        }

        // Full screen: the camera closes in only once both strips are there, and the strip for the screen drops
        // when the camera is back.
        full.target = if (wantFull && fullText != null) 1f else 0f
        full.advance(dt)
        frozenFull?.let { if (fullText != null) { full.value = it; full.velocity = 0f } }
        if (!wantFull && full.value < 0.002f && abs(full.velocity) < 0.01f) {
            full.value = 0f
            fullText?.let { for (b in bodies) b.showText(null, null, 0f, blank, sampler); engine.destroyTexture(it.texture) }
            fullText = null
            fullAsked = false
        }

        val t = active() ?: return
        frozenScroll?.let { t.scroll = it.coerceIn(0f, t.maxScroll); return }
        if (scrolling || dt <= 0f) return
        val top = t.maxScroll
        if (t.scroll < 0f || t.scroll > top) {
            // Past an end: ease back, critically damped.
            val edge = t.scroll.coerceIn(0f, top)
            t.scroll = edge + (t.scroll - edge) * kotlin.math.exp(-dt * 16f)
            scrollVelocity = 0f
        } else {
            t.scroll += scrollVelocity * dt
            scrollVelocity *= kotlin.math.exp(-dt * 3.2f)
            if (abs(scrollVelocity) < 4f) scrollVelocity = 0f
        }
    }

    private fun paintStrip(k: Int, kind: Kind) {
        val window = if (kind == Kind.FULL) CardPrint.FULL else CardPrint.BODY
        // Full screen shows the card at about the screen's pixel density, so its strip is printed that fine.
        val px = if (kind == Kind.FULL) heightPx / 1072f * FULL_FILL else 1024f / 768f
        val markdown = textOf(k, shownVersion(k)).orEmpty()
        val stamp = textStamp
        stripPainter.execute {
            if (!closed && textCard == k) stripDone.add(Painted(k, stamp, kind, CardPrint.bodyStrip(markdown, window, px, if (kind == Kind.FULL) CardPrint.FULL_LINE else CardPrint.BODY.w)))
        }
    }

    /** The column moved to card [k] (−1 for none to read): put the text of the previous one away (remembering where it was read to). */
    private fun dropText(k: Int) {
        val old = textCard
        val n = normal
        // The same card printed anew (another version): its old text is of no use.
        val same = old == k
        if (n != null && !same) {
            val at = n.scroll.coerceIn(0f, n.maxScroll)
            if (at > 0f) readTo[old] = at else readTo.remove(old)
            n.scroll = at
        }
        for (b in bodies) b.showText(null, null, 0f, blank, sampler)
        fullText?.let { engine.destroyTexture(it.texture) }
        if (n != null) {
            // It lingers only for a card that still shows that text: not one that went on to another version.
            if (same || faces.shows(old, orderOf(old)) || textStampOf(old) != textStamp) engine.destroyTexture(n.texture)
            else { lingering.remove(old)?.let { engine.destroyTexture(it.texture) }; lingering[old] = n }
        }
        normal = null; fullText = null
        normalAsked = false; fullAsked = false
        if (same) { wantFull = false; _fullScreen.value = false }
        textCard = k
        textStamp = textStampOf(k)
        scrollVelocity = 0f; scrolling = false
        // Back on a card whose strip is still there: read on from it.
        if (!same) lingering.remove(k)?.let { normal = it; normalAsked = true }
        while (lingering.size > MAX_LINGERING) {
            val first = lingering.keys.first()
            lingering.remove(first)?.let { engine.destroyTexture(it.texture) }
        }
    }

    // --- frame ---------------------------------------------------------------------------------------------
    fun update(dt: Float) {
        time += dt
        slotY = HOLD_Y + lifted()
        frozen?.let {
            if (it > count - 1 && count > 0) inputOn = true
            position.value = it; position.target = it; position.velocity = 0f
        }
        if (!dragging) position.advance(dt)
        activity.target = if (dragging) 1f else (abs(position.velocity) / 2.5f).coerceIn(0f, 1f)
        activity.advance(dt)
        val s = position.value
        val last = count - 1
        // The input card is back on the deck once the column is at rest on the newest message.
        if (inputOn && !dragging && frozen == null && position.target <= last && s <= last + 0.002f) inputOn = false
        if (drawing >= 0 && (drawing >= count || !dragging && abs(s - drawing) < 0.002f && abs(position.velocity) < 0.05f)) drawing = -1
        val n = items
        layout.layout(n, s, activity.value)
        faces.update(s, n)
        _inputOut.value = inputOn

        val k = s.roundToInt().coerceIn(0, max(0, n - 1))
        updateText(dt, k)
        updateSwing(dt)

        // The camera: the session rig, closing in for full-screen reading with a narrowing lens, so the card
        // grows to fill the screen's height while its perspective flattens out; lowered for the keyboard.
        val f = full.value
        fovNow = Motion.mix(FOV, FULL_FOV, f)
        val filled = Motion.mix(Card.H / (2 * normalDistance() * tanHalf(FOV)), FULL_FILL, f)
        distNow = Card.H / (2 * tanHalf(fovNow) * filled)
        val dist = distNow
        lowered.target = if (inputOn) loweringFor(keyboardPx) else 0f
        lowered.advance(dt)
        dropNow = lowered.value * worldPerPx()
        val eyeY = slotY - dropNow
        // Arriving, the camera follows the deck up off the floor, a little slower than it rises, so the deck comes
        // closer as the floor falls away below; then it comes round from the floor's view to eye level with the
        // slot as the deck opens.
        val c = Motion.smooth(CAM_FROM, 1f, arrive)
        val lift = lifted()
        val tp = TableScene.PITCH * PI.toFloat() / 180
        val ey = Motion.mix(TableScene.DIST * kotlin.math.sin(tp) + lift * CAM_FOLLOW, eyeY, c)
        val ez = Motion.mix(TableScene.DIST * kotlin.math.cos(tp), dist, c)
        val ty = Motion.mix(lift, eyeY, c)
        fovCam = Motion.mix(TableScene.FOV, fovNow, c)
        camera.setProjection(fovCam.toDouble(), aspect.toDouble(), 0.05, 60.0, Camera.Fov.VERTICAL)
        camera.lookAt(0.0, ey.toDouble(), ez.toDouble(), 0.0, ty.toDouble(), 0.0, 0.0, 1.0, 0.0)
        engine.lightManager.let { lm ->
            val li = lm.getInstance(fill)
            val ly = slotY + FILL_FROM[1]; val lz = dist * FILL_FROM[2]
            lm.setPosition(li, FILL_FROM[0], ly, lz)
            lm.setDirection(li, FILL_AT[0] - FILL_FROM[0], slotY + FILL_AT[1] - ly, FILL_AT[2] - lz)
        }

        // The card drawn off the deck: the input card while it is short of the slot, or a reply that arrived. Not
        // while arriving or leaving: then every card goes with the column into the deck (a spring a hair short of
        // the input card left it standing in the air while the rest was put away).
        val drawn = when {
            arrive < 1f -> -1
            inputOn && s < inputIndex - 0.002f -> inputIndex
            drawing >= 0 && s < drawing - 0.002f -> drawing
            else -> -1
        }
        // Closed in and still: the foreground draws the text, the card shows paper under it.
        val ft = fullText
        val over = ft != null && wantFull && f > 0.995f && frozenFull == null
        overlay.update(over, ft?.strip, sx(CardPrint.FULL.u0), sy(CardPrint.FULL.v0), sx(CardPrint.FULL.u1), sy(CardPrint.FULL.v1), cardPx() / 1072f, ft?.scroll ?: 0f, ft?.height ?: 0f)
        val mix = if (over) 2f else Motion.smooth(0.1f, 0.65f, f)
        val lo = (k - WINDOW).coerceAtLeast(0)
        val hi = (k + WINDOW + 1).coerceAtMost(n - 1)
        arriveLo = lo; arriveHi = hi
        // A lingering strip goes once its card's face is printed where it was read to, or the card is gone; it is
        // unbound in the loop below and destroyed after it.
        val retired = lingering.entries.filter { (i, _) -> i !in lo..hi || faces.sideFor(i) === blank || faces.current(i) }
            .map { it.key }.mapNotNull { lingering.remove(it) }
        val writingNow = inputOn && !dragging && abs(s - inputIndex) < 0.01f && abs(position.velocity) < 0.3f
        val glow = GLOW * (0.75f + 0.25f * sin(time * 2.4f))
        placeStack(k, dt)
        for ((slot, body) in bodies.withIndex()) {
            val i = lo + slot
            if (i > hi) { body.showText(null, null, 0f, blank, sampler); body.glow = 0f; hide(body.entity); continue }
            if (i == drawn) placeDrawn(body, s - (i - 1)) else { place(body, i); body.curl = Curl.FLAT }
            if (i == stackK && mainMoved) stackPlace(body, i, mainPose, mainZ, mainX)
            body.printFace(frontSide(i), sampler)
            when {
                i == textCard -> body.showText(normal, fullText, mix, blank, sampler)
                i == inputIndex && inputOn -> body.showText(if (writingNow) null else draftLayer, null, 0f, blank, sampler)
                else -> body.showText(lingering[i], null, 0f, blank, sampler)
            }
            body.glow = if (cards.getOrNull(i)?.live == true) glow else 0f
            show(body.entity)
        }
        retired.forEach { engine.destroyTexture(it.texture) }
        block(older, 0, lo - 1, faceDown = true)
        block(newer, hi + 1, n - 1, faceDown = false)
        placeDeck(s, drawn)
        placeHand(dist)
        publishWriting(writingNow)
    }

    /**
     * How far (screen px) to lower the camera for a keyboard [kb] px tall (scene-spec §10): the card keeps its
     * size and moves up until its text window clears the keyboard, but never so far that its top leaves the
     * screen; the top half of the card always shows.
     */
    private fun loweringFor(kb: Float): Float {
        if (kb <= 0f) return 0f
        val card = cardPx()
        val top = heightPx / 2 - card / 2
        val windowBottom = top + card * CardPrint.BODY.v1
        val need = windowBottom - (heightPx - kb - 16f * heightPx / 2000f)
        return need.coerceIn(0f, (top - heightPx * TOP_MARGIN).coerceAtLeast(0f))
    }

    private fun publishWriting(now: Boolean) {
        if (_writing.value != now) _writing.value = now
        if (!now) return
        val w = CardPrint.BODY
        val kbTop = heightPx - keyboardPx
        val r = floatArrayOf(sx(w.u0), sy(w.v0), sx(w.u1), min(sy(w.v1), if (keyboardPx > 0f) kbTop - 12f else Float.MAX_VALUE), cardPx() / 1072f)
        val o = _inputWindow.value
        if ((0..4).any { abs(r[it] - o[it]) > 0.5f }) _inputWindow.value = r
    }

    /** Where the hand card's centre is, relative to the camera: ahead [HAND_AHEAD], its top [HAND_SHOW] of its
     *  height above the bottom of the screen; it sinks out of sight for full-screen reading. */
    private fun handCentre(): FloatArray {
        val halfH = HAND_AHEAD * tanHalf(fovCam)
        val h = Card.H * HAND_SCALE
        val show = HAND_SHOW - maxOf(full.value, 1f - Motion.smooth(0.6f, 1f, arrive)) * (HAND_SHOW + 0.15f)
        return floatArrayOf(0f, -halfH + h * show - h / 2, -HAND_AHEAD)
    }

    private fun placeHand(dist: Float) {
        handCard.printFace(hands[if (generating && hands.size > 1) 1 else 0], sampler)
        val c = handCentre()
        // Held by the camera, wherever it is looking (it comes up from the floor while the session arrives).
        camera.getModelMatrix(camModel)
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, c[0], c[1], c[2])
        Matrix.rotateM(m, 0, HAND_LEAN, 1f, 0f, 0f)
        Matrix.rotateM(m, 0, HAND_ROLL, 0f, 0f, 1f)
        Matrix.scaleM(m, 0, HAND_SCALE, HAND_SCALE, HAND_SCALE)
        Matrix.multiplyMM(m, 0, camModel, 0, m.copyOf(), 0)
        engine.transformManager.let { it.setTransform(it.getInstance(handCard.entity), m) }
        show(handCard.entity)
    }

    /** Whether ([x], [y]) on screen is on the part of the hand card that shows. */
    fun handHit(x: Float, y: Float): Boolean {
        if (wantFull) return false
        val c = handCentre()
        val t = tanHalf(fovCam)
        val d = HAND_AHEAD
        val halfW = Card.W * HAND_SCALE / 2
        val top = c[1] + Card.H * HAND_SCALE / 2
        val x0 = widthPx / 2 * (1 - halfW / (d * t * aspect)); val x1 = widthPx / 2 * (1 + halfW / (d * t * aspect))
        val y0 = heightPx / 2 * (1 - top / (d * t))
        return x in x0..x1 && y >= y0
    }

    /** Card [i] at its place in the column; leaves its matrix in [base] too. */
    private fun place(body: CardBody, i: Int) {
        var a = layout.angle[i]
        val f = abs(sin(a))
        // Cards turning into a stack sit slightly askew, as cards do.
        var jx = jitter(i, 1) * 0.012f * f
        var y = slotY + layout.y[i]
        var z = layout.z[i] + jitter(i, 2) * 0.012f * f
        var jr = jitter(i, 3) * 0.028f * f
        val e = arrivalOf(i)
        if (e < 1f) {
            // From its place in the deck lifted into the air, back up, rising a little above its path as it goes.
            y = Motion.mix(inDeck(i) + lifted(), y, e) + sin(e * PI.toFloat()) * ARC
            z = Motion.mix(0f, z, e)
            a = Motion.mix(PI.toFloat() / 2, a, e)
            jx *= e; jr *= e
        }
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, jx, y, z)
        Matrix.rotateM(m, 0, a * DEG, 1f, 0f, 0f)
        Matrix.rotateM(m, 0, jr * DEG, 0f, 0f, 1f)
        System.arraycopy(m, 0, base, 0, 16)
        engine.transformManager.let { it.setTransform(it.getInstance(body.entity), m) }
    }

    /** Where the top of the deck is: its centre y and z, relative to the reading slot. */
    private val deckAt = FloatArray(2)

    private fun deckPlace(s: Float, drawn: Int) {
        // The deck lies after the last card that is not being drawn, as that card's next neighbour would; it
        // stays put while a card is drawn off it.
        val settledItems = items - if (drawn >= 0) 1 else 0
        if (settledItems <= 0) { deckAt[0] = -Card.H; deckAt[1] = 0f; return }
        deckLayout.layout(settledItems + 1, min(s, (settledItems - 1).toFloat()), activity.value)
        deckAt[0] = deckLayout.y[settledItems] - Card.H * 0.12f
        deckAt[1] = deckLayout.z[settledItems]
    }

    private fun placeDeck(s: Float, drawn: Int) {
        deckPlace(s, drawn)
        // Arriving, the blanks are the bottom of the deck in the air: they stay there while the cards above them
        // fly out, and go to their place under the newest card along with it, the last of all (and first as it
        // closes again). They fill out to their own thickness on the way, so no card is ever missing or added.
        val e = if (arrive >= 1f) 1f else Motion.smooth(BLANKS_FROM, 1f, opening())
        deck.cards = if (e < 1f) Motion.mix(DECK_CARDS * deckPitch() / Card.THICK, DECK_CARDS.toFloat(), e).roundToInt().coerceIn(1, DECK_CARDS) else DECK_CARDS
        val thick = deck.thickness
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, 0f, Motion.mix(thick / 2 + lifted(), slotY + deckAt[0] - thick / 2, e) + sin(e * PI.toFloat()) * ARC, Motion.mix(0f, deckAt[1], e))
        Matrix.rotateM(m, 0, 90f, 1f, 0f, 0f)
        engine.transformManager.let { it.setTransform(it.getInstance(deck.entity), m) }
        show(deck.entity)
    }

    /**
     * A card drawn [g] (0..1) of the way off the deck onto the reading slot, as the opening shot lifts the held
     * card: the whole near edge pinched and bent up first, then the card lifted on its far edge, the bend
     * springing flat as it rises (see [TableScene.update]).
     */
    private fun placeDrawn(body: CardBody, g: Float) {
        val p = g.coerceIn(0f, 1f)
        val peel = Motion.smooth(0f, 0.32f, p)
        val lift = Motion.smooth(0.12f, 1f, p)
        val bend = -TableScene.PEEL_ANGLE * peel * (1f - lift)
        body.curl = Curl(0f, 1f, PEEL_START, angle = bend, radius = (PEEL_LENGTH / abs(bend).coerceAtLeast(1e-3f)).coerceAtMost(100f))
        deckPlace(position.value, 0)
        val rest = slotY + deckAt[0] + Card.THICK / 2
        val far = deckAt[1] - Card.H / 2
        val hinge = -Card.H / 2 * (1f - lift)
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, 0f, Motion.mix(rest, slotY, lift), Motion.mix(far, 0f, lift))
        Matrix.rotateM(m, 0, Motion.mix(90f, 0f, lift), 1f, 0f, 0f)
        Matrix.translateM(m, 0, 0f, -hinge, 0f)
        System.arraycopy(m, 0, base, 0, 16)
        engine.transformManager.let { it.setTransform(it.getInstance(body.entity), m) }
    }

    /**
     * The face on card [i]: its own, or, while its own is still being printed with the version a swipe brought
     * up, that version's face from the stack (the same print).
     */
    private fun frontSide(i: Int): CardSide {
        if (i != stackK || faces.current(i)) return faces.sideFor(i)
        val v = shownVersion(i)
        return if (fanFaces.shows(v, fanOrder(i, v))) fanFaces.sideFor(v) else faces.sideFor(i)
    }

    // Where the top card of the stack goes this frame (see placeStack): its fan depth, its depth back, its slide.
    private var mainMoved = false
    private var mainPose = 0f
    private var mainZ = 0f
    private var mainX = 0f

    /**
     * The stack of versions of card [k] (see the class comment): the other versions fanned out behind it from its
     * bottom edge once it is at rest there, and a swipe under way. Each version has a depth: 0 on top, 1 to
     * [FAN_CARDS] fanned out one more corner each (the backmost always shows last), [HIDDEN] for the ones
     * between, squared up behind the last corner.
     */
    private fun placeStack(k: Int, dt: Float) {
        stackK = k
        mainMoved = false
        val c = cards.getOrNull(k)
        val swiping = swinging && swingCard == k
        val animating = swiping && stackDir != 0
        if (c == null || inputOn && k == inputIndex) { spread.target = 0f; spread.advance(dt); fan.forEach { hide(it.entity) }; return }
        val cur = if (swiping) swingFrom else shownVersion(k)
        val n = if (swiping) swingVersions else max(c.versions, cur + 1)
        val target = if (animating) swingTarget else -1
        val nT = if (target >= 0) max(n, target + 1) else n
        spread.target = if (n > 1 && abs(position.value - k) < 0.3f && !dragging && arrive >= 1f || animating) 1f else 0f
        spread.advance(dt)

        // Faces for the versions that show or may come up next.
        val want = ArrayList<Int>(8)
        for (d in intArrayOf(1, -1, 2, 0, -2)) want += ((cur + d) % n + n) % n
        if (canRewrite(k)) want += c.versions
        if (animating) { want += target; want += swingFrom }
        fanFaces.keep(want.distinct())

        if (swiping && stackDir == 0 && stretch.value != 0f) { mainMoved = true; mainPose = 0f; mainZ = 0f; mainX = stretch.value }
        val p = stackP.value
        val e = Motion.smooth(0f, 1f, p)
        var used = 0
        for (v in 0 until max(n, nT)) {
            // The new version (v == n) waits squared up right under the top card; nothing else is new.
            val isNew = v >= n
            val fromZ = if (isNew) 0.5f else depthOf(v, cur, n)
            val fromPose = if (isNew) 0f else min(fromZ, FAN_CARDS.toFloat())
            val toZ = if (target < 0) fromZ else depthOf(v, target, nT)
            val toPose = min(toZ, FAN_CARDS.toFloat())
            val mover = animating && v == (if (stackDir > 0) cur else target)
            val z: Float; val pose: Float; var x = 0f
            if (mover) {
                x = -stackDir * SWING_OUT * (if (p < 0.5f) p * 2f else (1f - p) * 2f)
                if (p < 0.5f) { z = fromZ; pose = fromPose } else { z = toZ; pose = toPose }
            } else {
                z = Motion.mix(fromZ, toZ, e); pose = Motion.mix(fromPose, toPose, e)
            }
            if (v == cur) {
                if (animating) { mainMoved = true; mainPose = pose; mainZ = z; mainX = x }
                continue
            }
            if (!mover && (z > FAN_CARDS + 0.25f || spread.value < 0.01f && !animating)) continue
            val body = fan.getOrNull(used++) ?: break
            stackPlace(body, k, pose, z, x)
            body.printFace(if (fanFaces.shows(v, fanOrder(k, v))) fanFaces.sideFor(v) else blank, sampler)
            body.glow = 0f
            show(body.entity)
        }
        for (j in used until fan.size) hide(fan[j].entity)
    }

    /** Depth of version [v] in a stack of [n] with [top] on top (see [placeStack]). */
    private fun depthOf(v: Int, top: Int, n: Int): Float {
        if (v >= n) return HIDDEN
        val d = ((v - top) % n + n) % n
        return when {
            d == 0 -> 0f
            n - 1 <= FAN_CARDS || d < FAN_CARDS -> d.toFloat()
            d == n - 1 -> FAN_CARDS.toFloat()
            else -> HIDDEN
        }
    }

    /**
     * A card of the stack of card [k]: at [k]'s place, fanned out [pose] corners (pivoting on its bottom edge) and
     * set back [z] places, slid [x] sideways and tilted a little the way it goes.
     */
    private fun stackPlace(body: CardBody, k: Int, pose: Float, z: Float, x: Float) {
        val sp = spread.value
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, x, slotY + layout.y[k], layout.z[k])
        Matrix.rotateM(m, 0, layout.angle[k] * DEG, 1f, 0f, 0f)
        Matrix.rotateM(m, 0, -x * 9f, 0f, 0f, 1f)
        Matrix.translateM(m, 0, pose * 0.012f * sp, -Card.H / 2, -z * 0.004f)
        Matrix.rotateM(m, 0, -pose * FAN_DEG * sp, 0f, 0f, 1f)
        Matrix.translateM(m, 0, 0f, Card.H / 2, 0f)
        engine.transformManager.let { it.setTransform(it.getInstance(body.entity), m) }
    }

    // --- arriving -------------------------------------------------------------------------------------------
    /** Floor height of card [i]'s centre in the deck it rises from: oldest on top, blanks under the newest. */
    private fun inDeck(i: Int): Float = (DECK_CARDS + (count - 1 - i) + 0.5f) * deckPitch()

    /** How far apart the cards lie in that deck: as many as the session has, squeezed into its thickness. */
    private fun deckPitch(): Float = deckCards * Card.THICK / (count + DECK_CARDS).coerceAtLeast(1)

    /** Cards to draw for a stack of [n] that has come [e] of the way out of the deck: squeezed as in the deck
     *  until the very end of the way, by when the older stack is off the top of the screen. */
    private fun squeezed(n: Int, e: Float): Int =
        Motion.mix(n * deckPitch() / Card.THICK, n.toFloat(), Motion.smooth(0.85f, 1f, e)).roundToInt().coerceIn(1, MAX_BLOCK)

    /**
     * How far card [i] has come out of the deck, 0..1, for [arrive]: the cards of the window one after another
     * from the oldest, the newest last, ending as [arrive] reaches 1; the older stack before them, the newer
     * one after.
     */
    private fun arrivalOf(i: Int): Float {
        if (arrive >= 1f) return 1f
        val a = opening()
        if (i < arriveLo) return Motion.smooth(0.02f, 0.5f, a)
        if (i > arriveHi) return Motion.smooth(0.5f, 1f, a)
        val span = (arriveHi - arriveLo).coerceAtLeast(1)
        val start = 0.12f + 0.43f * (i - arriveLo) / span
        return Motion.smooth(start, start + 0.45f, a)
    }

    /** How high the deck has lifted off the floor: all the way up by the time it starts to open. */
    private fun lifted(): Float = LIFT * Motion.smooth(0f, LIFT_END, arrive)

    /** How far the deck in the air has opened into the column, 0..1. */
    private fun opening(): Float = ((arrive - SPREAD_FROM) / (1f - SPREAD_FROM)).coerceIn(0f, 1f)

    /** Cards [from]..[to], all lying flat in a tight stack, as one block. */
    private fun block(body: CardBody, from: Int, to: Int, faceDown: Boolean) {
        if (to < from) { hide(body.entity); return }
        val n = (to - from + 1).coerceAtMost(MAX_BLOCK)
        var y = slotY + (layout.y[from] + layout.y[to]) / 2
        var z = (layout.z[from] + layout.z[to]) / 2
        var a = if (faceDown) 90f else -90f
        val e = arrivalOf(from)
        body.cards = if (e < 1f) squeezed(n, e) else n
        if (e < 1f) {
            y = Motion.mix((inDeck(from) + inDeck(to)) / 2 + lifted(), y, e) + sin(e * PI.toFloat()) * ARC
            z = Motion.mix(0f, z, e)
            a = Motion.mix(90f, a, e)
        }
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, 0f, y, z)
        Matrix.rotateM(m, 0, a, 1f, 0f, 0f)
        engine.transformManager.let { it.setTransform(it.getInstance(body.entity), m) }
        show(body.entity)
    }

    private fun show(e: Int) { if (shown.add(e)) scene.addEntity(e) }
    private fun hide(e: Int) { if (shown.remove(e)) scene.remove(e) }

    /** Distance at which the reading card fills [FILL_H] of the screen height or [FILL_W] of its width. */
    private fun normalDistance(): Float {
        val t = tanHalf(FOV)
        return max((Card.H / FILL_H) / (2 * t), (Card.W / FILL_W) / (2 * t * aspect))
    }

    fun destroy() {
        closed = true
        stripPainter.shutdownNow()
        dropText(-1)
        while (true) { stripDone.poll()?.strip?.bitmap?.recycle() ?: break }
        if (fillOn) scene.remove(fill)
        engine.destroyEntity(fill)
        com.google.android.filament.EntityManager.get().destroy(fill)
        for (e in shown.toList()) hide(e)
        bodies.forEach { it.destroy() }
        lingering.values.forEach { engine.destroyTexture(it.texture) }
        lingering.clear()
        draftLayer?.let { engine.destroyTexture(it.texture) }
        older.destroy(); newer.destroy(); deck.destroy(); handCard.destroy()
        fan.forEach { it.destroy() }
        faces.destroy()
        fanFaces.destroy()
    }

    companion object {
        const val FOV = 58f
        /** Full-screen reading: the narrower lens, and how much of the screen's height the card fills. */
        const val FULL_FOV = 24f
        const val FULL_FILL = 1.02f
        const val FILL_H = 0.54f
        const val FILL_W = 0.80f
        /** Where the reading slot is: where the held card of the table scene stands, under the key light. */
        const val HOLD_Y = TableScene.HOLD_Y
        /** Cards drawn one by one either side of the reading position. */
        const val WINDOW = 7
        /** Faces kept at full resolution around the reading position. */
        const val FACE_SLOTS = 9
        /** Most strips kept for cards turned away while their faces are printed again. */
        const val MAX_LINGERING = 3
        /** Thickest a stack block is drawn (its culling box is sized for it). */
        const val MAX_BLOCK = 2000
        /** Blank cards in the deck below the newest card. */
        const val DECK_CARDS = 24
        /** How far a card must be drawn (of the way to the slot) to stand when let go. */
        const val DRAW_AT = 0.35f
        /** How far past the input card a flick must carry (in cards) to send it. */
        const val SEND_AT = 0.18f
        /** How fast (cards a second) a flick up off the input card sends it, however short. */
        const val SEND_FLICK = 4f
        /** Least share of the screen height kept above the card while the keyboard is up. */
        const val TOP_MARGIN = 0.07f
        /** How far a card slides off to change version, and how the other versions fan out: corners that show,
         *  degrees each, cards drawn for them (with those coming and going in a swipe), faces kept for them. */
        const val SWING_OUT = 1.0f
        const val FAN_CARDS = 3
        const val FAN_DEG = 4.5f
        const val FAN_BODIES = 5
        const val FAN_FACES = 6
        /** Depth of versions squared up out of sight behind the last corner. */
        const val HIDDEN = FAN_CARDS + 0.5f
        /** How high a card rises above its straight path out of the deck. */
        const val ARC = 0.12f
        /** How high the deck lifts off the floor before it opens (55 cm: a card is 88 mm tall), by when (of
         *  [arrive]), and when it starts to open; the session then stands up there. When the camera starts
         *  coming round to eye level, and how much of the lift it follows before that. When the blanks leave the
         *  deck in the air (of the opening). */
        const val LIFT = 5.5f
        const val LIFT_END = 0.42f
        const val SPREAD_FROM = 0.38f
        const val CAM_FROM = 0.3f
        const val CAM_FOLLOW = 0.8f
        const val BLANKS_FROM = 0.55f
        /** How strongly the foil of a card being written glows. */
        const val GLOW = 0.55f
        /** The fill: off to the right and below the slot (z as a share of the camera distance), aimed where the
         *  nearest older card rests (relative to the slot). */
        const val FILL_CANDELA = 6f
        private val FILL_FROM = floatArrayOf(2.0f, -0.6f, 0.8f)
        private val FILL_AT = floatArrayOf(0f, 0.7f, -0.38f)
        /** The hand card: how far ahead of the camera, its size, how much of it shows, its lean and roll (°). */
        const val HAND_AHEAD = 0.8f
        const val HAND_SCALE = 0.36f
        const val HAND_SHOW = 0.34f
        const val HAND_LEAN = -16f
        const val HAND_ROLL = 3f
        const val FLING_TIME = 0.18f
        const val FLING_GROWTH = 0.08f
        private const val PEEL_START = -0.3f
        private const val PEEL_LENGTH = Card.H / 2 - PEEL_START
        private const val DEG = 180f / PI.toFloat()
        /** What a reply shows before its first words, and the line under the input card's window. */
        private const val THINKING = "*……*"
        private const val INPUT_HINT = "写好后上滑出牌"
        private const val RETRY_HINT = "没有回复 · 左滑重新请求"

        /** A steady pseudo-random value in -0.5..0.5 for card [i]. */
        private fun jitter(i: Int, salt: Int): Float {
            var h = i * 374761393 + salt * 668265263
            h = (h xor (h ushr 13)) * 1274126177
            return ((h xor (h ushr 16)) and 0xFFFF) / 65535f - 0.5f
        }
    }
}

/** A texture holding [bitmap], with mipmaps; the bitmap may be recycled afterwards, as the table scene does. */
internal fun uploadTexture(engine: Engine, bitmap: android.graphics.Bitmap, srgb: Boolean): com.google.android.filament.Texture {
    val tex = com.google.android.filament.Texture.Builder()
        .width(bitmap.width).height(bitmap.height)
        .levels(0xff)
        .sampler(com.google.android.filament.Texture.Sampler.SAMPLER_2D)
        .format(if (srgb) com.google.android.filament.Texture.InternalFormat.SRGB8_A8 else com.google.android.filament.Texture.InternalFormat.RGBA8)
        .usage(com.google.android.filament.Texture.Usage.DEFAULT or com.google.android.filament.Texture.Usage.GEN_MIPMAPPABLE)
        .build(engine)
    com.google.android.filament.android.TextureHelper.setBitmap(engine, tex, 0, bitmap)
    tex.generateMipmaps(engine)
    return tex
}

/** What the table scene shares with a session: the card mesh and materials, the sampler and the printed sides. */
data class CardKit(
    val mesh: CardMesh,
    val cardMaterial: com.google.android.filament.Material,
    val edgeMaterial: com.google.android.filament.Material,
    val sampler: TextureSampler,
    val finish: com.google.android.filament.Texture,
    val blank: CardSide,
    val back: CardSide,
)
