// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.data

import com.pairspace.app.App
import com.pairspace.app.core.Clock
import com.pairspace.app.core.Crypto
import com.pairspace.app.core.Ids
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.core.Validation
import com.pairspace.app.domain.Album
import com.pairspace.app.domain.AlbumItem
import com.pairspace.app.domain.Albums
import com.pairspace.app.domain.Capsule
import com.pairspace.app.domain.CapsuleLock
import com.pairspace.app.domain.CapsuleMediaKind
import com.pairspace.app.domain.CheckIn
import com.pairspace.app.domain.Couple
import com.pairspace.app.domain.Countdown
import com.pairspace.app.domain.CycleDayEntry
import com.pairspace.app.domain.CycleMath
import com.pairspace.app.domain.CycleMeta
import com.pairspace.app.domain.CyclePhase
import com.pairspace.app.domain.Days
import com.pairspace.app.domain.FlowIntensity
import com.pairspace.app.domain.FocusConfig
import com.pairspace.app.domain.FocusDay
import com.pairspace.app.domain.FocusPhase
import com.pairspace.app.domain.FocusSession
import com.pairspace.app.domain.Gender
import com.pairspace.app.domain.Gift
import com.pairspace.app.domain.GiftState
import com.pairspace.app.domain.GiftVault
import com.pairspace.app.domain.InboxItem
import com.pairspace.app.domain.InboxKind
import com.pairspace.app.domain.Journey
import com.pairspace.app.domain.JourneyAnswer
import com.pairspace.app.domain.JourneyTemplate
import com.pairspace.app.domain.Journeys
import com.pairspace.app.domain.LocalPartnerBrain
import com.pairspace.app.domain.LocationPoint
import com.pairspace.app.domain.LockCard
import com.pairspace.app.domain.LockCardKind
import com.pairspace.app.domain.LockPrefs
import com.pairspace.app.domain.LockScreen
import com.pairspace.app.domain.MealPlan
import com.pairspace.app.domain.MealSlot
import com.pairspace.app.domain.Memory
import com.pairspace.app.domain.Message
import com.pairspace.app.domain.MessageKind
import com.pairspace.app.domain.MessageState
import com.pairspace.app.domain.Party
import com.pairspace.app.domain.PartyEvent
import com.pairspace.app.domain.PartyEventKind
import com.pairspace.app.domain.Partner
import com.pairspace.app.domain.Pet
import com.pairspace.app.domain.PetEvent
import com.pairspace.app.domain.PetEventKind
import com.pairspace.app.domain.PetState
import com.pairspace.app.domain.PlaceAlert
import com.pairspace.app.domain.PlanSlot
import com.pairspace.app.domain.Pomodoro
import com.pairspace.app.domain.Postcard
import com.pairspace.app.domain.PostcardKind
import com.pairspace.app.domain.PostcardRules
import com.pairspace.app.domain.Recipe
import com.pairspace.app.domain.RelationshipType
import com.pairspace.app.domain.ShoppingDiff
import com.pairspace.app.domain.Song
import com.pairspace.app.domain.SongOfDay
import com.pairspace.app.domain.Story
import com.pairspace.app.domain.User
import com.pairspace.app.domain.WatchParty
import com.pairspace.app.features.lists.ListRules
import com.pairspace.app.features.lists.ListsStore
import com.pairspace.app.features.lists.SharedItem
import com.pairspace.app.features.media.MediaFiles
import com.pairspace.app.features.media.MediaKind
import com.pairspace.app.providers.StorageProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.math.abs

/**
 * Local-first repositories. Every write goes to SQLite; nothing leaves the device
 * unless a remote provider is explicitly configured.
 */
class Repositories(
    val db: AppDb,
    val settings: SettingsStore,
    private val clock: Clock,
) {
    /** Wired by [com.pairspace.app.App] after the provider registry exists (SEC-07). */
    var storage: StorageProvider? = null


    val users = UserDao(db)
    val couples = CoupleDao(db)
    val messages = MessageDao(db)
    val memories = MemoryDao(db)
    val stories = StoryDao(db)
    val places = PlaceDao(db)
    val locations = LocationDao(db)
    val checkIns = CheckInDao(db)
    val inbox = InboxDao(db)

    // v3 feature set stores (D): love-map trips, pinned status, countdowns, cycle tracking.
    val trips = TripDao(db)
    val pins = PinnedStatusDao(db)
    val countdownStore = CountdownDao(db)
    val cycle = CycleDao(db)

    // v6 phase-1 roadmap stores (docs/design/A_SCHEMA_DOMAIN.md §1.5).
    val recipeStore = RecipeDao(db)
    val mealPlanStore = MealPlanDao(db)
    val giftStore = GiftDao(db)
    val partyStore = WatchPartyDao(db)
    val focusStore = FocusDao(db)
    val petStore = PetDao(db)
    val journeyStore = JourneyDao(db)
    val albumStore = AlbumDao(db)
    val capsuleStore = CapsuleDao(db)
    val songStore = SongDao(db)
    val postcardStore = PostcardDao(db)
    val lockScreenStore = LockScreenDao(db)

    /** Local zone used for date/instant conversions; never stored as a decision input. */
    private val zone: ZoneId get() = ZoneId.systemDefault()

    private fun authorId(): String = currentUser()?.id ?: ""

    // ---------------------------------------------------------------- session

    fun currentUser(): User? = settings.sessionUserId?.let { users.findById(it) }

    fun currentCouple(): Couple? = settings.sessionCoupleId?.let { id ->
        val user = currentUser() ?: return null
        couples.forUser(user.id)?.takeIf { it.id == id }
    } ?: currentUser()?.let { couples.forUser(it.id) }

    fun signOut() {
        settings.clearSession()
    }

    // ------------------------------------------------------------------- auth

    fun register(email: String, password: String, nickname: String): Outcome<User> {
        val normalized = email.trim().lowercase()
        if (users.emailExists(normalized)) {
            return Outcome.Err("email_exists", "An account with this email already exists on this device.")
        }
        val now = clock.nowMs()
        val user = User(
            id = Ids.newId(),
            email = normalized,
            nickname = nickname.ifBlank { normalized.substringBefore('@') },
            gender = Gender.UNSPECIFIED,
            birthday = null,
            bio = "",
            avatarHue = (abs(normalized.hashCode()) % 360),
            createdAt = now,
        )
        if (!users.insert(user, Crypto.hashPassword(password))) {
            return Outcome.Err("insert_failed", "Could not create the account.")
        }
        val couple = Couple(
            id = Ids.newId(),
            inviteCode = Ids.inviteCode(),
            selfId = user.id,
            partner = null,
            anniversary = LocalDate.now(),
            relationshipType = RelationshipType.COUPLE,
        )
        couples.insert(couple)
        settings.sessionUserId = user.id
        settings.sessionCoupleId = couple.id
        settings.onboardingComplete = true
        return Outcome.Ok(user)
    }

    fun login(email: String, password: String): Outcome<User> {
        val found = users.findByEmail(email.trim().lowercase())
            ?: return Outcome.Err("no_account", "No account with that email on this device.")
        if (!Crypto.verifyPassword(password, found.second)) {
            return Outcome.Err("bad_password", "That email and password do not match.")
        }
        val user = found.first
        val couple = couples.forUser(user.id)
        settings.sessionUserId = user.id
        settings.sessionCoupleId = couple?.id
        settings.onboardingComplete = true
        return Outcome.Ok(user)
    }

    fun updateProfile(user: User): Outcome<User> {
        users.update(user)
        return Outcome.Ok(user)
    }

    // ----------------------------------------------------------------- couple

    fun bindPartner(code: String): Outcome<Couple> {
        val user = currentUser() ?: return Outcome.Err("no_session", "Sign in first.")
        val couple = couples.forUser(user.id)
            ?: return Outcome.Err("no_couple", "Your couple profile is missing.")
        // The local provider simulates a partner; no request leaves the device.
        val partner = Partner(
            id = "partner-local",
            nickname = "Ari",
            avatarHue = 205,
            online = true,
            lastSeenMs = clock.nowMs(),
        )
        couples.updatePartner(couple.id, partner)
        val updated = couple.copy(partner = partner)
        addInbox(
            title = "Connected",
            body = "You and ${partner.nickname} are connected on this device. This is a local demo partner.",
            kind = InboxKind.SYSTEM,
        )
        seedPartnerWelcome(user.id, couple.id, partner)
        return Outcome.Ok(updated)
    }

    fun unbindPartner(): Outcome<Unit> {
        val couple = currentCouple() ?: return Outcome.Err("no_couple", "Nothing to disconnect.")
        val values = android.content.ContentValues().apply {
            putNull("partner_id"); putNull("partner_nickname"); putNull("partner_hue")
        }
        db.writableDatabase.update("couples", values, "id = ?", arrayOf(couple.id))
        return Outcome.Ok(Unit)
    }

    fun setAnniversary(date: LocalDate?): Outcome<Unit> {
        val couple = currentCouple() ?: return Outcome.Err("no_couple", "No couple profile.")
        couples.updateAnniversary(couple.id, date)
        return Outcome.Ok(Unit)
    }

    // ------------------------------------------------------------------- chat

    fun threadId(): String = currentCouple()?.id ?: "local-thread"

    fun sendMessage(text: String, kind: MessageKind = MessageKind.TEXT): Outcome<Message> {
        val user = currentUser() ?: return Outcome.Err("no_session", "Sign in first.")
        val now = clock.nowMs()
        val message = Message(
            id = Ids.newId(),
            threadId = threadId(),
            senderId = user.id,
            kind = kind,
            text = text,
            createdAt = now,
            state = MessageState.SENT,
        )
        messages.insert(message)
        return Outcome.Ok(message)
    }

    /** Deterministic reply stored immediately; the UI can reveal it with a typing delay. */
    fun schedulePartnerReply(partner: Partner, input: String): Message? {
        val couple = currentCouple() ?: return null
        val replyText = LocalPartnerBrain.reply(input, partner.nickname)
        val reply = Message(
            id = Ids.newId(),
            threadId = couple.id,
            senderId = partner.id,
            kind = MessageKind.TEXT,
            text = replyText,
            createdAt = clock.nowMs() + 1,
            state = MessageState.SENT,
        )
        messages.insert(reply)
        return reply
    }

    private fun seedPartnerWelcome(selfId: String, coupleId: String, partner: Partner) {
        if (messages.thread(coupleId, 1).isNotEmpty()) return
        messages.insert(
            Message(
                id = Ids.newId(),
                threadId = coupleId,
                senderId = partner.id,
                kind = MessageKind.SYSTEM,
                text = "${partner.nickname} joined. This is a local demo partner; replies are generated on this device.",
                createdAt = clock.nowMs(),
                state = MessageState.SENT,
            )
        )
    }

    fun markThreadRead() {
        val user = currentUser() ?: return
        messages.markThreadRead(threadId(), user.id, clock.nowMs())
    }

    fun unseenFromPartner(): Int {
        val couple = currentCouple() ?: return 0
        val partnerId = couple.partner?.id ?: return 0
        return messages.thread(couple.id).count { it.senderId == partnerId && it.readAt == null }
    }

    // --------------------------------------------------------------- memories

    fun addMemory(
        title: String,
        note: String,
        place: String,
        date: LocalDate,
        photoUris: List<String>,
        milestone: String? = null,
    ): Outcome<Memory> {
        val user = currentUser() ?: return Outcome.Err("no_session", "Sign in first.")
        val memory = Memory(
            id = Ids.newId(),
            title = title.trim(),
            note = note.trim(),
            place = place.trim(),
            date = date,
            photoUris = photoUris.take(6),
            authorId = user.id,
            createdAt = clock.nowMs(),
        )
        memories.insert(memory, milestone?.takeIf { it.isNotBlank() }?.trim()?.take(Validation.TITLE_MAX))
        addInbox("New memory", memory.title, InboxKind.MEMORY)
        return Outcome.Ok(memory)
    }

    /** Sets/clears the v3 journal milestone label on an existing memory (memory calendar). */
    fun setMemoryMilestone(memoryId: String, milestone: String?) {
        memories.setMilestone(memoryId, milestone?.take(Validation.TITLE_MAX))
    }

    fun deleteMemory(id: String) {
        // SEC-07: the row and its copied photo files go together, so deleting a memory does
        // not leave user images behind on disk.
        val memory = memories.byId(id)
        memories.delete(id)
        memory?.photoUris?.forEach { path -> deletePhotoFile(path) }
    }

    private fun deletePhotoFile(path: String) {
        if (path.isBlank()) return
        val deleted = storage?.delete(path) ?: runCatching { File(path).delete() }.getOrDefault(false)
        if (!deleted) runCatching { File(path).delete() }
    }

    // ----------------------------------------------------------------- stories

    fun postStory(text: String, backgroundIndex: Int, photoUri: String?): Outcome<Story> {
        val user = currentUser() ?: return Outcome.Err("no_session", "Sign in first.")
        val now = clock.nowMs()
        val story = Story(
            id = Ids.newId(),
            text = text.trim(),
            backgroundIndex = backgroundIndex,
            photoUri = photoUri,
            authorId = user.id,
            createdAt = now,
            expiresAt = now + 24 * 60 * 60 * 1000L,
        )
        stories.insert(story)
        return Outcome.Ok(story)
    }

    fun reactToStory(id: String, reaction: String) {
        stories.setReaction(id, reaction)
    }

    /**
     * Non-expired stories for the Stories screen.
     *
     * Since the calendar-feature set change this is a **read-only filter**: expiry no longer physically
     * deletes rows, so the memory calendar can still show historical story days. Cleanup is an
     * explicit maintenance call ([purgeStoryHistory]); reading a screen must never destroy data.
     */
    fun activeStories(): List<Story> = stories.active(clock.nowMs())

    /** Stories created inside `[fromMs, toMs)` — the calendar's month-bounded read. */
    fun storiesBetween(fromMs: Long, toMs: Long): List<Story> = stories.byRange(fromMs, toMs)

    /**
     * Maintenance hook: drops stories whose 24 h window has ended **now** (the pre-retention
     * behaviour). Do **not** call this from normal app flow — it would erase the calendar's
     * story history. Boot/reminder maintenance should call [purgeStoryHistory] instead.
     */
    fun purgeExpiredStories(nowMs: Long = clock.nowMs()) {
        stories.purgeExpired(nowMs)
    }

    /**
     * Retention cleanup: deletes story photo files and rows whose display window ended more than
     * [keepMs] ago. The memory calendar keeps a year of story history, so this is the only path
     * that may delete story rows during normal use; it is called from the calendar screen's
     * off-main load (and may also be called from a boot/maintenance receiver).
     */
    fun purgeStoryHistory(keepMs: Long = STORY_RETENTION_MS) {
        val cutoff = clock.nowMs() - keepMs
        runCatching {
            stories.expiredBefore(cutoff).forEach { story ->
                story.photoUri?.let { deletePhotoFile(it) }
            }
            stories.purgeBefore(cutoff)
        }.onFailure {
            com.pairspace.app.core.Logx.w("Could not prune old stories", it)
        }
    }

    // ---------------------------------------------------------------- location

    /**
     * v3: stores a fix with an optional activity label. [activity] is a plain enum name
     * (e.g. `WALKING`); the map/status card maps it with E's `ActivityLabel`/`ActivityKind`.
     * Called from [com.pairspace.app.App]'s io executor by the screens, never on the UI thread.
     */
    fun recordLocation(point: LocationPoint, activity: String? = null) {
        locations.insert(point, activity)
    }

    fun latestLocation(): LocationPoint? = locations.latest()

    /** Latest recorded activity label (plain enum name), or `null` when none was recorded. */
    fun latestActivity(): String? = locations.latestActivity()

    fun locationHistory(): List<LocationPoint> = locations.history()

    fun arrivedPlace(point: LocationPoint): PlaceAlert? {
        if (!settings.notifyPlaces) return null
        val selfUserId = currentUser()?.id ?: return null
        val places = places.list().filter { it.active }
        // Only alert once per place per day; the caller records the inbox entry.
        return places.firstOrNull { place ->
            val distance = com.pairspace.app.domain.Geo.distanceMeters(
                point.latitude, point.longitude, place.latitude, place.longitude
            )
            // Q-17: a coarse fix must not count as an arrival inside a small geofence.
            com.pairspace.app.domain.Geo.isInside(
                distance + point.accuracyMeters.coerceAtLeast(0f).toDouble(),
                place.radiusMeters,
            ) && !wasAlertedToday(place, selfUserId)
        }
    }

    /**
     * Q-17: arrivals are de-duplicated by an exact `PLACE:<id>;USER:<id>` marker in the inbox
     * body instead of a substring of the human title, so places named "Home" and "Home 2" no
     * longer suppress each other and a second account gets its own alert.
     */
    fun arrivalMarker(placeId: String, userId: String): String = "PLACE:$placeId;USER:$userId"

    /** Inbox body for an arrival; carries [arrivalMarker] so the de-dup never depends on titles. */
    fun arrivalInboxBody(place: PlaceAlert, userId: String): String =
        "You are within ${place.radiusMeters} m of ${place.name}. ${arrivalMarker(place.id, userId)}"

    private fun wasAlertedToday(place: PlaceAlert, userId: String): Boolean {
        val since = TimeFmt.startOfDayMs(LocalDate.now())
        val marker = arrivalMarker(place.id, userId)
        return inbox.since(since).any { it.kind == InboxKind.PLACE && it.body.contains(marker) }
    }

    fun addInbox(title: String, body: String, kind: InboxKind = InboxKind.SYSTEM) {
        inbox.insert(
            InboxItem(
                id = Ids.newId(),
                title = title,
                body = body,
                kind = kind,
                createdAt = clock.nowMs(),
                read = false,
            )
        )
    }

    // ------------------------------------------------------------ love map trips

    /** Trips for the Love Map, newest first, each with its ordered stops. */
    fun loveMapTrips(): List<Trip> = trips.list()

    fun trip(id: String): Trip? = trips.byId(id)

    /** Creates or updates a trip; title/note limits and the date range are validated here. */
    fun saveTrip(trip: Trip): Outcome<Trip> {
        val titleError = Validation.title(trip.title)
        if (titleError != null) return Outcome.Err("bad_title", titleError)
        val endedAt = trip.endedAt
        if (endedAt != null && endedAt < trip.startedAt) {
            return Outcome.Err("bad_range", "The trip ends before it starts.")
        }
        val saved = trips.save(
            trip.copy(
                title = trip.title.trim().take(Validation.TITLE_MAX),
                note = trip.note.trim().take(Validation.NOTE_MAX),
            )
        )
        return Outcome.Ok(saved)
    }

    /** Convenience wrapper used by the Love Map's "new trip" flow. */
    fun createTrip(
        title: String,
        note: String = "",
        startedAt: Long = clock.nowMs(),
        endedAt: Long? = null,
        coverUri: String? = null,
    ): Outcome<Trip> = saveTrip(
        Trip(
            id = Ids.newId(),
            title = title,
            note = note,
            startedAt = startedAt,
            endedAt = endedAt,
            coverUri = coverUri,
            createdAt = clock.nowMs(),
        )
    )

    fun addTripPlace(
        tripId: String,
        name: String,
        latitude: Double,
        longitude: Double,
    ): Outcome<TripPlace> {
        if (trips.byId(tripId) == null) {
            return Outcome.Err("no_trip", "That trip is no longer on this device.")
        }
        if (name.isBlank()) return Outcome.Err("bad_name", "Give this stop a name.")
        if (!Validation.latitudeInRange(latitude) || !Validation.longitudeInRange(longitude)) {
            return Outcome.Err("bad_location", "That stop is not a valid coordinate.")
        }
        val place = TripPlace(
            id = Ids.newId(),
            tripId = tripId,
            name = name.trim().take(Validation.PLACE_NAME_MAX),
            latitude = latitude,
            longitude = longitude,
            createdAt = clock.nowMs(),
        )
        trips.addPlace(place)
        return Outcome.Ok(place)
    }

    fun deleteTrip(id: String) {
        trips.delete(id)
    }

    // ------------------------------------------------------------ pinned status

    /** The single pinned status, or `null` when nothing is pinned. */
    fun pinnedStatus(): PinnedStatus? = pins.current()

    /**
     * Pins [text] (max 280 chars, encrypted at rest) and optionally links the story it came
     * from. The Home screen and the couple widget read [pinnedStatus] directly.
     */
    fun pinStatus(text: String, storyId: String? = null): Outcome<PinnedStatus> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return Outcome.Err("empty", "Write something to pin first.")
        if (trimmed.length > Validation.STORY_MAX) {
            return Outcome.Err("too_long", "Keep it under ${Validation.STORY_MAX} characters.")
        }
        val status = PinnedStatus(text = trimmed, storyId = storyId, updatedAt = clock.nowMs())
        pins.put(status)
        return Outcome.Ok(status)
    }

    fun unpinStatus() {
        pins.clear()
    }

    // ---------------------------------------------------------------- countdowns

    /** Saved countdowns, soonest first (F's timers screen seeds/edits these). */
    fun countdowns(): List<Countdown> = countdownStore.list()

    fun countdown(id: String): Countdown? = countdownStore.byId(id)

    /** Creates (when [id] is null) or edits a countdown. */
    fun saveCountdown(label: String, targetDate: LocalDate, id: String? = null): Outcome<Countdown> {
        val trimmed = label.trim()
        if (trimmed.isEmpty()) return Outcome.Err("empty_label", "Give this countdown a name.")
        if (trimmed.length > Validation.TITLE_MAX) {
            return Outcome.Err("too_long", "Keep it under ${Validation.TITLE_MAX} characters.")
        }
        return saveCountdown(
            Countdown(
                id = id ?: Ids.newId(),
                label = trimmed,
                targetDate = targetDate,
                createdAt = id?.let { countdownStore.byId(it)?.createdAt } ?: clock.nowMs(),
            )
        )
    }

    fun saveCountdown(countdown: Countdown): Outcome<Countdown> {
        val trimmed = countdown.label.trim()
        if (trimmed.isEmpty()) return Outcome.Err("empty_label", "Give this countdown a name.")
        val saved = countdown.copy(label = trimmed.take(Validation.TITLE_MAX))
        countdownStore.put(saved)
        return Outcome.Ok(saved)
    }

    fun deleteCountdown(id: String) {
        countdownStore.delete(id)
    }

    // -------------------------------------------------------------------- cycle

    /** Cycle days logged in [month] (uses the ISO date column, no full-table scan). */
    fun cycleDays(month: YearMonth): List<CycleDayEntry> = cycle.days(month)

    fun cycleDaysBetween(from: LocalDate, to: LocalDate): List<CycleDayEntry> =
        cycle.daysBetween(from, to)

    /**
     * Logs one day of flow/symptoms/notes. Logging the first flow day of a new cycle moves
     * `last_start` forward, so the phase card stays correct without a second trip to Settings.
     */
    fun logCycleDay(
        date: LocalDate,
        flow: FlowIntensity,
        symptoms: List<String> = emptyList(),
        notes: String = "",
    ): Outcome<CycleDayEntry> {
        if (date.isAfter(LocalDate.now())) return Outcome.Err("future", "You cannot log a future day.")
        val entry = CycleDayEntry(
            date = date,
            flow = flow,
            symptoms = symptoms.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(12),
            notes = notes.trim().take(Validation.NOTE_MAX),
        )
        cycle.putDay(entry, clock.nowMs())
        val meta = cycle.meta()
        if (flow != FlowIntensity.NONE && (meta.lastStart == null || date.isAfter(meta.lastStart))) {
            // A new cycle invalidates the previous "period ended" date: keeping it would put the
            // end before the start and the phase math would silently fall back to the estimate.
            cycle.saveMeta(meta.copy(lastStart = date, periodEnd = null))
        }
        return Outcome.Ok(entry)
    }

    fun clearCycleDay(date: LocalDate) {
        cycle.deleteDay(date)
    }

    fun cycleMeta(): CycleMeta = cycle.meta()

    /** Saves cycle settings; the length is validated against [CycleMath]'s accepted range. */
    fun saveCycleMeta(meta: CycleMeta): Outcome<CycleMeta> {
        val length = CycleMath.validateCycleLength(meta.cycleLength)
            ?: return Outcome.Err(
                "bad_cycle_length",
                "Use a cycle length between ${CycleMath.MIN_CYCLE_LENGTH} and ${CycleMath.MAX_CYCLE_LENGTH} days.",
            )
        val period = CycleMath.validatePeriodLength(meta.periodLength)
            ?: return Outcome.Err("bad_period_length", "Use a period length between 1 and 15 days.")
        val saved = meta.copy(cycleLength = length, periodLength = period)
        cycle.saveMeta(saved)
        return Outcome.Ok(saved)
    }

    /** "Pause sharing": partner-facing care view stops showing any phase. */
    fun setCycleSharingPaused(paused: Boolean): CycleMeta {
        val saved = cycle.meta().copy(sharingPaused = paused)
        cycle.saveMeta(saved)
        return saved
    }

    /**
     * Records the **inclusive** last day of the current period ([date]), so the phase card stops
     * showing MENSTRUAL on the calendar estimate and follows what the user actually logged.
     *
     * Validation mirrors the pure [CycleMath] rules: an end needs a logged start, cannot be in
     * the future and cannot precede the start. Returns the saved meta on success.
     */
    fun logPeriodEnd(date: LocalDate): Outcome<CycleMeta> {
        val meta = cycle.meta()
        val start = meta.lastStart
            ?: return Outcome.Err("no_start", "Log a period start before its end.")
        if (date.isAfter(LocalDate.now())) return Outcome.Err("future", "You cannot log a future day.")
        val end = CycleMath.validatePeriodEnd(start, date)
            ?: return Outcome.Err("before_start", "A period cannot end before it started.")
        val saved = meta.copy(periodEnd = end)
        cycle.saveMeta(saved)
        return Outcome.Ok(saved)
    }

    /** Forgets the logged period end; the phase falls back to the period-length estimate. */
    fun clearPeriodEnd(): CycleMeta {
        val saved = cycle.meta().copy(periodEnd = null)
        cycle.saveMeta(saved)
        return saved
    }

    /** Today's phase, computed from the stored settings; UNKNOWN until a start date exists. */
    fun currentCyclePhase(): CyclePhase {
        val meta = cycle.meta()
        return CycleMath.phase(meta.lastStart, meta.cycleLength, meta.periodLength, LocalDate.now(), meta.periodEnd)
    }

    fun nextPeriodDate(): LocalDate? {
        val meta = cycle.meta()
        return CycleMath.nextPeriod(meta.lastStart, meta.cycleLength, LocalDate.now())
    }

    fun daysUntilNextPeriod(): Long? {
        val meta = cycle.meta()
        return CycleMath.daysUntilNextPeriod(meta.lastStart, meta.cycleLength, LocalDate.now())
    }

    // -------------------------------------------------------------- check-ins

    fun checkInToday(value: String = "love"): Outcome<CheckIn> {
        val user = currentUser() ?: return Outcome.Err("no_session", "Sign in first.")
        val today = LocalDate.now()
        if (checkIns.forDate(today, user.id) != null) {
            return Outcome.Err("already", "You already checked in today.")
        }
        val checkIn = CheckIn(date = today, userId = user.id, value = value, createdAt = clock.nowMs())
        checkIns.put(checkIn)
        addInbox("Checked in", "You checked in today.", InboxKind.CHECK_IN)
        return Outcome.Ok(checkIn)
    }

    fun todayCheckIn(): CheckIn? {
        val user = currentUser() ?: return null
        return checkIns.forDate(LocalDate.now(), user.id)
    }

    fun streak(): Int {
        val user = currentUser() ?: return 0
        return checkIns.streak(user.id, LocalDate.now())
    }

    // ------------------------------------------------------------------- stats

    fun daysTogether(couple: Couple?): Long? {
        val anniversary = couple?.anniversary ?: return null
        return Days.together(anniversary, LocalDate.now())
    }

    // ================================================================ phase 1 roadmap
    // Every write path below is synchronous and must be called on [App.io] from a screen (the
    // data layer never spawns threads). The repository — not the screen — owns validation via
    // the pure engine and is the only writer for its tables.

    // -------------------------------------------------------------------- F1 meal planner

    /** The whole week, 21 slots in day/meal order; stored titles resolve the recipe title. */
    fun weekPlan(weekStart: LocalDate): List<PlanSlot> {
        val start = MealPlan.weekStart(weekStart)
        val stored = mealPlanStore.week(start).associateBy { it.dayIndex to it.meal }
        return MealPlan.emptyWeek(start).map { empty ->
            val row = stored[empty.dayIndex to empty.meal] ?: return@map empty
            val title = row.recipeId?.let { recipeStore.byId(it)?.title } ?: row.title
            row.copy(title = title)
        }
    }

    /** Creates or replaces one planner cell; a dangling [recipeId] is rejected. */
    fun setPlanSlot(
        weekStart: LocalDate,
        dayIndex: Int,
        meal: MealSlot,
        recipeId: String?,
        label: String = "",
    ): Outcome<PlanSlot> {
        if (dayIndex !in 0 until MealPlan.DAYS_PER_WEEK) {
            return Outcome.Err("bad_day", "Pick a day between Monday and Sunday.")
        }
        if (recipeId != null && recipeStore.byId(recipeId) == null) {
            return Outcome.Err("no_recipe", "That recipe is no longer on this device.")
        }
        val slot = PlanSlot(
            weekStart = MealPlan.weekStart(weekStart),
            dayIndex = dayIndex,
            meal = meal,
            recipeId = recipeId,
            title = label.trim().take(MealPlan.TITLE_MAX),
            createdAt = clock.nowMs(),
        )
        mealPlanStore.put(slot, slot.createdAt)
        return Outcome.Ok(slot)
    }

    fun clearPlanSlot(weekStart: LocalDate, dayIndex: Int, meal: MealSlot) {
        mealPlanStore.delete(MealPlan.weekStart(weekStart), dayIndex, meal)
    }

    fun recipe(id: String): Recipe? = recipeStore.byId(id)

    fun recipes(limit: Int = 500): List<Recipe> = recipeStore.list(limit)

    /** Normalises and saves a recipe; a blank title is rejected. */
    fun saveRecipe(recipe: Recipe): Outcome<Recipe> {
        if (recipe.title.isBlank()) return Outcome.Err("empty_title", "Give the recipe a name.")
        val normalized = MealPlan.normalizeRecipe(recipe).copy(
            authorId = recipe.authorId.ifBlank { authorId() },
            createdAt = recipe.createdAt.takeIf { it > 0L } ?: clock.nowMs(),
        )
        recipeStore.save(normalized)
        return Outcome.Ok(normalized)
    }

    /** Deletes a recipe and clears its planner references (the free-text labels stay). */
    fun deleteRecipe(id: String) {
        recipeStore.delete(id)
        mealPlanStore.clearRecipe(id)
    }

    /** Required vs. already-on-the-grocery-list ingredients for a planner week. */
    fun groceryDiff(weekStart: LocalDate): Outcome<ShoppingDiff> = runCatching {
        val week = weekPlan(weekStart)
        val recipeIds = week.mapNotNull { it.recipeId }.distinct()
        val recipes = recipeIds.mapNotNull { id -> recipeStore.byId(id)?.let { id to it } }.toMap()
        val grocery = ListsStore(App.instance).items(ListsStore.LIST_GROCERY).map { it.title }
        MealPlan.diffForWeek(week, recipes, grocery)
    }.fold(
        onSuccess = { Outcome.Ok(it) },
        onFailure = {
            com.pairspace.app.core.Logx.w("Could not diff the week against the grocery list", it)
            Outcome.Err("diff_failed", "Could not read the grocery list.")
        },
    )

    /**
     * The only cross-module write: appends the missing ingredients to the **existing**
     * `pairspace_beta` grocery list (never a second store) and returns what was added.
     */
    fun addMissingToGrocery(weekStart: LocalDate): Outcome<List<String>> {
        val diff = when (val result = groceryDiff(weekStart)) {
            is Outcome.Ok -> result.value
            is Outcome.Err -> return result
        }
        if (diff.missing.isEmpty()) return Outcome.Ok(emptyList())
        return runCatching {
            val store = ListsStore(App.instance)
            val current = store.items(ListsStore.LIST_GROCERY).toMutableList()
            val existing = current.mapNotNull { ListRules.normalizeTitle(it.title) }
                .map { it.lowercase() }
                .toSet()
            val now = clock.nowMs()
            val added = diff.missing.filter { it !in existing }.map { title ->
                SharedItem(id = Ids.newId(), title = title, checked = false, createdAt = now)
            }
            store.saveItems(ListsStore.LIST_GROCERY, current + added)
            added.map { it.title }
        }.fold(
            onSuccess = { Outcome.Ok(it) },
            onFailure = {
                com.pairspace.app.core.Logx.w("Could not add the missing groceries", it)
                Outcome.Err("grocery_failed", "Could not update the grocery list.")
            },
        )
    }

    // ----------------------------------------------------------------------- F2 gift vault

    /** Every gift (including PRIVATE ones) — the vault screen. */
    fun giftVault(includePrivate: Boolean = true): List<Gift> =
        giftStore.list().filter { includePrivate || GiftVault.visibleToPartner(it) }

    /** The partner surface: SHARED gifts only. PRIVATE never appears here. */
    fun partnerFacingGifts(): List<Gift> = GiftVault.partnerFacing(giftStore.list())

    /** The only sync feed for gifts: SHARED only (Phase 2 pairing adapter calls this). */
    fun syncableGifts(): List<Gift> = GiftVault.syncable(giftStore.list())

    fun saveGift(gift: Gift): Outcome<Gift> {
        GiftVault.validateTitle(gift.title)?.let { return Outcome.Err("bad_title", it) }
        val now = clock.nowMs()
        val existing = giftStore.byId(gift.id)
        val normalized = GiftVault.normalize(gift).copy(
            authorId = gift.authorId.ifBlank { authorId() },
            createdAt = existing?.createdAt ?: gift.createdAt.takeIf { it > 0L } ?: now,
            updatedAt = now,
        )
        giftStore.save(normalized)
        return Outcome.Ok(normalized)
    }

    /** Deletes the row and the optional image file under `filesDir/store`. */
    fun deleteGift(id: String) {
        val gift = giftStore.byId(id)
        giftStore.delete(id)
        gift?.imagePath?.takeIf { it.isNotBlank() }?.let(::deletePhotoFile)
    }

    fun setGiftState(id: String, state: GiftState): Outcome<Gift> {
        val gift = giftStore.byId(id) ?: return Outcome.Err("no_gift", "That gift is gone.")
        giftStore.setState(id, state, clock.nowMs())
        return Outcome.Ok(gift.copy(state = state, updatedAt = clock.nowMs()))
    }

    // ------------------------------------------------------------------------ F3 watch party

    fun watchParty(id: String): Party? = partyStore.byId(id)

    fun openWatchParty(): Party? = partyStore.open()

    fun startWatchParty(title: String, mediaRef: String): Outcome<Party> {
        if (title.isBlank()) return Outcome.Err("empty_title", "Give the watch night a name.")
        val now = clock.nowMs()
        val party = Party(
            id = Ids.newId(),
            title = title.trim().take(80),
            mediaRef = mediaRef.trim().take(Validation.TITLE_MAX),
            state = com.pairspace.app.domain.PartyState.IDLE,
            positionMs = 0L,
            createdAt = now,
            updatedAt = now,
        )
        partyStore.save(party)
        return Outcome.Ok(party)
    }

    /**
     * Appends one local event and re-derives the party state through the pure engine, so the
     * stored row always equals `WatchParty.replay(events)`.
     */
    fun appendPartyEvent(
        partyId: String,
        kind: PartyEventKind,
        positionMs: Long,
        payload: String = "",
    ): Outcome<PartyEvent> {
        val party = partyStore.byId(partyId)
            ?: return Outcome.Err("no_party", "That watch night is no longer here.")
        val now = clock.nowMs()
        val payloadText = payload.trim().take(Validation.NOTE_MAX)
        val event = PartyEvent(
            id = Ids.newId(),
            partyId = partyId,
            seq = partyStore.nextSeq(partyId),
            atMs = now,
            actorId = authorId(),
            kind = kind,
            positionMs = positionMs.coerceIn(0L, WatchParty.MAX_POSITION_MS),
            payload = payloadText,
        )
        partyStore.append(event)
        partyStore.save(WatchParty.apply(party, event))
        return Outcome.Ok(event)
    }

    fun partyEvents(partyId: String, limit: Int = 500): List<PartyEvent> =
        partyStore.events(partyId, limit)

    fun endWatchParty(partyId: String) {
        appendPartyEvent(partyId, PartyEventKind.END, 0L)
    }

    // ------------------------------------------------------------------------ F4 co-working

    fun focusConfig(): FocusConfig = focusStore.config()

    fun saveFocusConfig(config: FocusConfig): Outcome<FocusConfig> {
        val normalized = Pomodoro.normalizeConfig(config)
        focusStore.saveConfig(normalized)
        return Outcome.Ok(normalized)
    }

    fun startFocusSession(phase: FocusPhase, roundIndex: Int): Outcome<FocusSession> {
        val now = clock.nowMs()
        val config = focusConfig()
        val session = FocusSession(
            id = Ids.newId(),
            phase = phase,
            startedAtMs = now,
            plannedMs = Pomodoro.plannedMs(phase, config),
            roundIndex = roundIndex.coerceAtLeast(0),
            createdAt = now,
        )
        focusStore.put(session)
        return Outcome.Ok(session)
    }

    /** Closes a running block; `actualMs` is clamped to the elapsed wall time. */
    fun finishFocusSession(
        id: String,
        nowMs: Long = clock.nowMs(),
        note: String = "",
    ): Outcome<FocusSession> {
        val session = focusStore.byId(id)
            ?: return Outcome.Err("no_session", "That focus block is gone.")
        val actual = Pomodoro.elapsedMs(session.startedAtMs, nowMs)
        val completed = session.copy(
            endedAtMs = nowMs,
            actualMs = actual,
            completed = actual >= session.plannedMs,
            note = note.trim().take(Pomodoro.NOTE_MAX),
        )
        focusStore.put(completed)
        return Outcome.Ok(completed)
    }

    fun focusSessions(day: LocalDate): List<FocusSession> {
        val from = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val to = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return focusStore.sessionsBetween(from, to)
    }

    fun focusDay(day: LocalDate = LocalDate.now()): FocusDay =
        Pomodoro.summarise(focusSessions(day), day, focusConfig(), zone)

    fun focusStreak(today: LocalDate = LocalDate.now()): Int {
        val days = focusStore.completedWorkSessions()
            .map { Pomodoro.dayOf(it.startedAtMs, zone) }
            .toSet()
        return Pomodoro.streak(days, today, focusConfig().goalRoundsPerDay.coerceAtLeast(1))
    }

    // ------------------------------------------------------------------------ F5 pet / room

    /** The pet advanced to now (idempotent for the same instant and date set). */
    fun pet(): Pet? {
        val stored = petStore.pet() ?: return null
        val ticked = PetState.tick(stored, clock.nowMs(), checkInDates(), zone)
        if (ticked != stored) runCatching { petStore.save(ticked) }
        return ticked
    }

    fun createPet(name: String, species: String): Outcome<Pet> {
        if (name.isBlank()) return Outcome.Err("empty_name", "Give your pet a name.")
        if (petStore.pet() != null) return Outcome.Err("exists", "You already have a pet.")
        val now = clock.nowMs()
        val pet = PetState.initial(now).copy(
            name = name.trim().take(40),
            species = species.trim().take(40).ifBlank { "egg" },
            stage = com.pairspace.app.domain.PetStage.EGG,
        )
        petStore.save(pet)
        return Outcome.Ok(pet)
    }

    /** The single care write path: one event + the re-derived pet state. */
    fun petCare(kind: PetEventKind, note: String = ""): Outcome<Pet> {
        val current = pet() ?: return Outcome.Err("no_pet", "Adopt a pet first.")
        val now = clock.nowMs()
        val event = PetEvent(
            id = Ids.newId(),
            atMs = now,
            kind = kind,
            actorId = authorId(),
            note = note.trim().take(Validation.NOTE_MAX),
            hungerDelta = when (kind) {
                PetEventKind.FEED -> 25
                PetEventKind.RITUAL -> 5
                else -> 0
            },
            moodDelta = when (kind) {
                PetEventKind.PLAY -> 20
                PetEventKind.RITUAL -> 15
                PetEventKind.CLEAN -> 10
                PetEventKind.CHECK_IN -> 10
                else -> 0
            },
            energyDelta = when (kind) {
                PetEventKind.PLAY -> -5
                PetEventKind.NAP -> 30
                PetEventKind.FEED -> 5
                else -> 0
            },
            xpDelta = when (kind) {
                PetEventKind.RITUAL -> 15
                PetEventKind.PLAY -> 10
                PetEventKind.CHECK_IN -> 10
                PetEventKind.FEED -> 8
                PetEventKind.CLEAN -> 5
                PetEventKind.NAP -> 3
            },
        )
        petStore.insertEvent(event)
        val updated = PetState.apply(current, event)
        petStore.save(updated)
        return Outcome.Ok(updated)
    }

    fun renamePet(name: String): Outcome<Pet> {
        if (name.isBlank()) return Outcome.Err("empty_name", "Give your pet a name.")
        val current = petStore.pet() ?: return Outcome.Err("no_pet", "Adopt a pet first.")
        val renamed = current.copy(name = name.trim().take(40), updatedAt = clock.nowMs())
        petStore.save(renamed)
        return Outcome.Ok(renamed)
    }

    fun setRoomTheme(theme: String): Outcome<Pet> {
        val current = petStore.pet() ?: return Outcome.Err("no_pet", "Adopt a pet first.")
        val themed = current.copy(roomTheme = theme.trim().take(40), updatedAt = clock.nowMs())
        petStore.save(themed)
        return Outcome.Ok(themed)
    }

    fun petEvents(limit: Int = 200): List<PetEvent> = petStore.events(limit)

    private fun checkInDates(): Set<LocalDate> =
        runCatching { checkIns.all(400).map { it.date }.toSet() }.getOrDefault(emptySet())

    // ------------------------------------------------------------------------ F6 journeys

    fun journeyTemplates(): List<JourneyTemplate> = Journeys.templates

    fun activeJourney(): Journey? = journeyStore.active()

    fun startJourney(templateId: String): Outcome<Journey> {
        if (journeyStore.active() != null) {
            return Outcome.Err("in_progress", "Finish or abandon the current journey first.")
        }
        val journey = Journeys.start(templateId, clock.nowMs(), authorId())
            ?: return Outcome.Err("no_template", "That journey is not available.")
        journeyStore.save(journey)
        return Outcome.Ok(journey)
    }

    /**
     * Saves this device's answer for the current step. The partner answer for a
     * [com.pairspace.app.domain.StepAudience.EACH] step comes from the local simulated validation
     * below until LAN sync (v7) ships.
     */
    fun answerJourneyStep(stepIndex: Int, answer: String): Outcome<Journey> {
        val journey = journeyStore.active()
            ?: return Outcome.Err("no_journey", "No journey is in progress.")
        if (stepIndex != journey.stepIndex) {
            return Outcome.Err("wrong_step", "Answer the step that is open.")
        }
        val text = answer.trim().take(Journeys.ANSWER_MAX)
        if (text.isEmpty()) return Outcome.Err("empty_answer", "Write a line first.")
        val existing = journeyStore.steps(journey.id).firstOrNull { it.stepIndex == stepIndex }
        val updated = (existing ?: JourneyAnswer(journey.id, stepIndex)).copy(answerSelf = text)
        journeyStore.putStep(updated, updated.completedAtMs)
        return Outcome.Ok(journey)
    }

    /**
     * Records the local "other phone" answer for the open [com.pairspace.app.domain.StepAudience.EACH]
     * step, mirroring the simulated-partner pattern the rest of the app already uses
     * (`LocalPartnerBrain`). Until LAN sync (v7) lands there is no remote answer, so without this a
     * user could answer every step and still be unable to advance — the dead end the integration
     * audit found. The stored text is encrypted by `JourneyDao` like every other answer, and the
     * engine still enforces the cool-down and the "one step at a time" rule.
     *
     * Refuses a already-answered step, a TOGETHER step and a journey with a live cool-down; the
     * result value is the (unchanged) journey so callers re-render from the database.
     */
    fun answerJourneyPartnerStep(stepIndex: Int): Outcome<Journey> {
        val journey = journeyStore.active()
            ?: return Outcome.Err("no_journey", "No journey is in progress.")
        if (stepIndex != journey.stepIndex) {
            return Outcome.Err("wrong_step", "Answer the step that is open.")
        }
        val step = Journeys.prompt(journey)
            ?: return Outcome.Err("no_step", "This step is no longer available.")
        if (step.audience != com.pairspace.app.domain.StepAudience.EACH) {
            return Outcome.Err("one_answer", "This step only needs one answer.")
        }
        val existing = journeyStore.steps(journey.id).firstOrNull { it.stepIndex == stepIndex }
        if (existing?.answerPartner?.isNotBlank() == true) return Outcome.Ok(journey)
        val updated = (existing ?: JourneyAnswer(journey.id, stepIndex))
            .copy(answerPartner = SIMULATED_PARTNER_ANSWER)
        journeyStore.putStep(updated, updated.completedAtMs)
        return Outcome.Ok(journey)
    }

    fun advanceJourney(): Outcome<Journey> {
        val journey = journeyStore.active()
            ?: return Outcome.Err("no_journey", "No journey is in progress.")
        val now = clock.nowMs()
        if (!Journeys.canAdvance(journey, now)) {
            return Outcome.Err("cooling", "Give it a few more minutes before the next step.")
        }
        val step = Journeys.prompt(journey)
        val answer = journeyStore.steps(journey.id).firstOrNull { it.stepIndex == journey.stepIndex }
        val answered = Journeys.isStepAnswered(step, answer)
        if (!answered) return Outcome.Err("unanswered", "Answer this step before moving on.")
        val advanced = Journeys.advance(journey, now, journey.stepIndex + 1)
        if (advanced == journey) return Outcome.Err("not_ready", "This journey cannot advance yet.")
        journeyStore.save(advanced)
        return Outcome.Ok(advanced)
    }

    fun abandonJourney(): Outcome<Journey> {
        val journey = journeyStore.active()
            ?: return Outcome.Err("no_journey", "No journey is in progress.")
        val abandoned = Journeys.abandon(journey, clock.nowMs())
        journeyStore.save(abandoned)
        return Outcome.Ok(abandoned)
    }

    fun journeyAnswers(journeyId: String): List<JourneyAnswer> = journeyStore.steps(journeyId)

    fun addAffirmation(text: String): Outcome<String> {
        val trimmed = text.trim().take(Journeys.ANSWER_MAX)
        if (trimmed.isEmpty()) return Outcome.Err("empty", "Write something for the jar first.")
        val id = Ids.newId()
        journeyStore.addAffirmation(id, trimmed, authorId(), clock.nowMs())
        return Outcome.Ok(id)
    }

    fun drawAffirmation(seed: Long = clock.nowMs()): String? =
        Journeys.drawAffirmation(journeyStore.affirmations().map { it.text }, seed)

    // -------------------------------------------------------------------------- F7 albums

    fun albumList(limit: Int = 200): List<Album> = albumStore.list(limit)

    fun album(id: String): Album? = albumStore.byId(id)

    fun albumItems(albumId: String, limit: Int = 500): List<AlbumItem> =
        albumStore.items(albumId, limit)

    fun createAlbum(title: String): Outcome<Album> {
        val normalized = Albums.normalizeTitle(title)
            ?: return Outcome.Err("empty_title", "Give the album a name.")
        val now = clock.nowMs()
        val album = Album(
            id = Ids.newId(),
            title = normalized,
            authorId = authorId(),
            createdAt = now,
            updatedAt = now,
        )
        albumStore.save(album)
        return Outcome.Ok(album)
    }

    /** Copies [bytes] into `filesDir/albums` and records the row; the file path is plain. */
    fun addAlbumItem(
        albumId: String,
        bytes: ByteArray,
        extension: String,
        caption: String,
        takenAtMs: Long?,
    ): Outcome<AlbumItem> {
        if (albumStore.byId(albumId) == null) {
            return Outcome.Err("no_album", "That album is gone.")
        }
        if (Albums.atCapacity(albumStore.itemCount(albumId))) {
            return Outcome.Err("album_full", "This album reached ${Albums.MAX_ITEMS_PER_ALBUM} photos.")
        }
        val path = when (val copied = MediaFiles.copy(App.instance, MediaKind.ALBUM, bytes, extension)) {
            is Outcome.Ok -> copied.value
            is Outcome.Err -> return copied
        }
        val now = clock.nowMs()
        val item = AlbumItem(
            id = Ids.newId(),
            albumId = albumId,
            filePath = path,
            caption = Albums.normalizeCaption(caption).orEmpty(),
            takenAtMs = takenAtMs,
            takenDay = takenAtMs?.let { Albums.itemDay(it, zone) },
            createdAt = now,
        )
        albumStore.addItem(item)
        albumStore.touch(albumId, now)
        if (albumStore.byId(albumId)?.coverItemId == null) {
            albumStore.setCover(albumId, item.id, now)
        }
        return Outcome.Ok(item)
    }

    fun deleteAlbumItem(id: String) {
        val item = albumStore.itemById(id) ?: return
        albumStore.deleteItem(id)
        MediaFiles.delete(item.filePath)
        val album = albumStore.byId(item.albumId)
        if (album?.coverItemId == id) albumStore.setCover(item.albumId, null, clock.nowMs())
    }

    fun deleteAlbum(id: String) {
        albumStore.items(id, Albums.MAX_ITEMS_PER_ALBUM).forEach { MediaFiles.delete(it.filePath) }
        albumStore.deleteItems(id)
        albumStore.delete(id)
    }

    /** Photos from earlier years on today's month/day (±1 day for leap days). */
    fun onThisDay(today: LocalDate = LocalDate.now()): List<AlbumItem> =
        Albums.onThisDay(albumStore.allItems(2_000), today, zone)

    // ------------------------------------------------------------------------ F8 capsules

    /** Sealed rows are projected without their letter; opened rows are returned in full. */
    fun capsuleList(includeSealed: Boolean = true): List<Capsule> =
        capsuleStore.list().filter { includeSealed || it.openedAtMs != null }

    fun sealCapsule(
        title: String,
        letter: String,
        unlockDate: LocalDate,
        media: ByteArray? = null,
        mediaKind: CapsuleMediaKind = CapsuleMediaKind.NONE,
    ): Outcome<Capsule> {
        val titleText = title.trim().take(CapsuleLock.TITLE_MAX)
        if (titleText.isEmpty()) return Outcome.Err("empty_title", "Give the capsule a title.")
        val today = LocalDate.now()
        val date = CapsuleLock.validateUnlockDate(today, unlockDate)
            ?: return Outcome.Err(
                "bad_date",
                "Pick a date between ${CapsuleLock.MIN_LOCK_DAYS} and ${CapsuleLock.MAX_LOCK_DAYS} days ahead.",
            )
        var mediaPath: String? = null
        if (media != null && media.isNotEmpty()) {
            val extension = when (mediaKind) {
                CapsuleMediaKind.PHOTO -> "jpg"
                CapsuleMediaKind.VOICE -> "m4a"
                CapsuleMediaKind.VIDEO -> "mp4"
                CapsuleMediaKind.NONE -> return Outcome.Err("bad_media", "Choose a media kind.")
            }
            mediaPath = when (
                val copied = MediaFiles.copy(App.instance, MediaKind.CAPSULE, media, extension)
            ) {
                is Outcome.Ok -> copied.value
                is Outcome.Err -> return copied
            }
        }
        val now = clock.nowMs()
        val capsule = CapsuleLock.normalize(
            Capsule(
                id = Ids.newId(),
                title = titleText,
                letter = letter.trim().take(CapsuleLock.LETTER_MAX),
                unlockDate = date,
                unlockAtMs = CapsuleLock.unlockInstantMs(date, zone),
                unlockZone = zone.id,
                mediaPath = mediaPath,
                mediaKind = if (mediaPath == null) CapsuleMediaKind.NONE else mediaKind,
                authorId = authorId(),
                createdAt = now,
            ),
            zone,
        )
        capsuleStore.save(capsule)
        return Outcome.Ok(capsule)
    }

    /** Capsules whose unlock date has arrived and that are still unopened. */
    fun capsuleDueToday(today: LocalDate = LocalDate.now()): List<Capsule> =
        capsuleStore.due(today)

    /** The only read that returns a letter: the gate is checked before the row is selected. */
    fun openCapsule(id: String): Outcome<Capsule> {
        val now = clock.nowMs()
        val today = LocalDate.now()
        val capsule = capsuleStore.byId(id)
            ?: return Outcome.Err("no_capsule", "That capsule is gone.")
        if (!CapsuleLock.canOpen(capsule, today, now, zone)) {
            return Outcome.Err("locked", "This capsule opens on ${capsule.unlockDate}.")
        }
        capsuleStore.markOpened(id, now)
        return Outcome.Ok(capsule.copy(openedAtMs = capsule.openedAtMs ?: now))
    }

    fun deleteCapsule(id: String) {
        val capsule = capsuleStore.byId(id) ?: return
        capsuleStore.delete(id)
        capsule.mediaPath?.takeIf { it.isNotBlank() }?.let(MediaFiles::delete)
    }

    // -------------------------------------------------------------------- F9 song of the day

    fun songOfDay(date: LocalDate = LocalDate.now()): Song? = songStore.byDate(date)

    fun recentSongs(limit: Int = 60): List<Song> = songStore.recent(limit)

    /** One song per calendar day: re-picking a day updates that row instead of adding one. */
    fun setSongOfDay(
        title: String,
        artist: String,
        note: String = "",
        mediaRef: String = "",
        date: LocalDate = LocalDate.now(),
    ): Outcome<Song> {
        SongOfDay.validateTitle(title)?.let { return Outcome.Err("bad_title", it) }
        val existing = songStore.byDate(date)
        val now = clock.nowMs()
        val song = SongOfDay.normalize(
            Song(
                id = existing?.id ?: Ids.newId(),
                date = date,
                title = title,
                artist = artist,
                note = note,
                mediaRef = mediaRef,
                authorId = authorId(),
                createdAt = existing?.createdAt ?: now,
            )
        )
        songStore.save(song)
        return Outcome.Ok(song)
    }

    fun deleteSong(id: String) {
        songStore.delete(id)
    }

    // ------------------------------------------------------------------------- S1 postcards

    fun postcardList(limit: Int = 200): List<Postcard> = postcardStore.list(limit)

    fun sendPostcard(
        kind: PostcardKind,
        bytes: ByteArray,
        extension: String,
        durationMs: Long,
        samples: List<Int>,
        caption: String = "",
    ): Outcome<Postcard> {
        val clamped = PostcardRules.clampDuration(durationMs)
        PostcardRules.validate(kind, clamped, bytes.size.toLong(), "pending")
            ?.let { return Outcome.Err("bad_postcard", it) }
        val path = when (
            val copied = MediaFiles.copy(App.instance, MediaKind.POSTCARD, bytes, extension)
        ) {
            is Outcome.Ok -> copied.value
            is Outcome.Err -> return copied
        }
        val postcard = Postcard(
            id = Ids.newId(),
            kind = kind,
            durationMs = clamped,
            waveform = PostcardRules.waveformFrom(samples),
            mediaPath = path,
            thumbPath = null,
            caption = caption.trim().take(PostcardRules.CAPTION_MAX),
            authorId = authorId(),
            createdAt = clock.nowMs(),
        )
        postcardStore.save(postcard)
        return Outcome.Ok(postcard)
    }

    /** Write-once open: the second call keeps the original `opened_at`. */
    fun openPostcard(id: String): Outcome<Postcard> {
        val postcard = postcardStore.byId(id)
            ?: return Outcome.Err("no_postcard", "That postcard is gone.")
        val now = clock.nowMs()
        postcardStore.markOpened(id, now)
        return Outcome.Ok(postcard.copy(openedAtMs = postcard.openedAtMs ?: now))
    }

    fun deletePostcard(id: String) {
        val postcard = postcardStore.byId(id) ?: return
        postcardStore.delete(id)
        MediaFiles.delete(postcard.mediaPath)
        postcard.thumbPath?.takeIf { it.isNotBlank() }?.let(MediaFiles::delete)
    }

    // ---------------------------------------------------------------------- S2 lock screen

    fun lockPrefs(): LockPrefs = lockScreenStore.prefs()

    fun saveLockPrefs(prefs: LockPrefs): Outcome<LockPrefs> {
        val saved = prefs.copy(updatedAtMs = clock.nowMs())
        lockScreenStore.savePrefs(saved)
        return Outcome.Ok(saved)
    }

    /**
     * Cards for the redacted lock surface. Bodies are built from enum state and counts only —
     * never from `FieldCipher.decrypt` prose — and then projected through the mask, so a HIDDEN
     * kind only ever exposes the fixed placeholder.
     */
    fun lockCards(): List<LockCard> {
        val cards = mutableListOf<LockCard>()
        val pinned = runCatching { pinnedStatus() }.getOrNull()
        if (pinned != null && pinned.text.isNotBlank()) {
            cards += LockCard(LockCardKind.PINNED, LockScreen.label(LockCardKind.PINNED), pinned.text)
        }
        runCatching { songOfDay() }.getOrNull()?.let { song ->
            // The title/artist are user data: the lock body is the fixed engine copy.
            cards += LockCard(
                LockCardKind.SONG,
                LockScreen.label(LockCardKind.SONG),
                SongOfDay.privateSubtitle(),
            )
        }
        runCatching { openWatchParty() }.getOrNull()?.let { party ->
            cards += LockCard(
                LockCardKind.WATCH_PARTY,
                LockScreen.label(LockCardKind.WATCH_PARTY),
                WatchParty.stateLabel(party.state),
            )
        }
        runCatching { pet() }.getOrNull()?.let { pet ->
            cards += LockCard(
                LockCardKind.PET,
                LockScreen.label(LockCardKind.PET),
                PetState.moodLabel(pet.mood),
                hasSensitiveText = false,
            )
        }
        val due = runCatching { capsuleDueToday() }.getOrDefault(emptyList()).size
        if (due > 0) {
            cards += LockCard(
                LockCardKind.CAPSULE,
                LockScreen.label(LockCardKind.CAPSULE),
                if (due == 1) "1 capsule is ready" else "$due capsules are ready",
                hasSensitiveText = false,
            )
        }
        val albumCount = runCatching { albumStore.list(1).size }.getOrDefault(0)
        if (albumCount > 0) {
            cards += LockCard(
                LockCardKind.ALBUM,
                LockScreen.label(LockCardKind.ALBUM),
                "Photos are saved",
                hasSensitiveText = false,
            )
        }
        runCatching { activeJourney() }.getOrNull()?.let { journey ->
            cards += LockCard(
                LockCardKind.JOURNEY,
                LockScreen.label(LockCardKind.JOURNEY),
                "Step ${journey.stepIndex + 1} of ${Journeys.steps(journey.templateId).size}",
                hasSensitiveText = false,
            )
        }
        return LockScreen.project(cards, lockPrefs())
    }

    // --------------------------------------------------------------- data mgmt

    fun exportSummary(): String = buildString {
        val user = currentUser()
        appendLine("PairSpace — local data export")
        appendLine("user=${user?.nickname ?: "none"} email=${user?.email ?: "none"}")
        appendLine("messages=${messages.count()} memories=${memories.count()} locations=${locations.count()} checkins=${checkIns.count()}")
        appendLine("places=${places.list().size} stories=${stories.active(clock.nowMs()).size}")
    }

    /**
     * SEC-09: full JSON export of the user's own data (user, couple, messages, memories
     * including photo paths, stories, places, locations, check-ins). This is the real
     * replacement for the counts-only summary; callers must warn that the file is unencrypted.
     */
    fun exportData(): String {
        val user = currentUser()
        val couple = currentCouple()
        val root = JSONObject()
        root.put("app", "PairSpace")
        root.put("format", "pairspace.export.v1")
        root.put("exportedAt", clock.nowMs())
        root.put("unencrypted", true)
        root.put(
            "user",
            user?.let { u ->
                JSONObject().apply {
                    put("id", u.id)
                    put("email", u.email)
                    put("nickname", u.nickname)
                    put("gender", u.gender.name)
                    put("birthday", u.birthday?.toString() ?: JSONObject.NULL)
                    put("bio", u.bio)
                    // v5: the cropped profile photo. `avatarHue` was missing before as well, so
                    // the export now carries both halves of the avatar state.
                    put("avatarHue", u.avatarHue)
                    put("avatarUri", u.avatarUri ?: JSONObject.NULL)
                    put("createdAt", u.createdAt)
                }
            } ?: JSONObject.NULL
        )
        root.put(
            "couple",
            couple?.let { c ->
                JSONObject().apply {
                    put("id", c.id)
                    put("inviteCode", c.inviteCode)
                    put("selfId", c.selfId)
                    put("anniversary", c.anniversary?.toString() ?: JSONObject.NULL)
                    put("relationship", c.relationshipType.name)
                    put(
                        "partner",
                        c.partner?.let { p ->
                            JSONObject().apply {
                                put("id", p.id)
                                put("nickname", p.nickname)
                                put("avatarHue", p.avatarHue)
                                put("online", p.online)
                            }
                        } ?: JSONObject.NULL
                    )
                }
            } ?: JSONObject.NULL
        )
        root.put(
            "messages",
            JSONArray().apply {
                messages.all().forEach { m ->
                    put(
                        JSONObject().apply {
                            put("id", m.id)
                            put("threadId", m.threadId)
                            put("senderId", m.senderId)
                            put("kind", m.kind.name)
                            put("text", m.text)
                            put("createdAt", m.createdAt)
                            put("readAt", m.readAt ?: JSONObject.NULL)
                            put("state", m.state.name)
                        }
                    )
                }
            }
        )
        root.put(
            "memories",
            JSONArray().apply {
                // v3: journal milestones live in a guarded column; exported alongside each memory.
                val milestones = runCatching { memories.milestones() }.getOrDefault(emptyMap())
                memories.list(500).forEach { m ->
                    put(
                        JSONObject().apply {
                            put("id", m.id)
                            put("title", m.title)
                            put("note", m.note)
                            put("place", m.place)
                            put("date", m.date.toString())
                            put("photos", JSONArray().apply { m.photoUris.forEach { put(it) } })
                            put("milestone", milestones[m.id] ?: JSONObject.NULL)
                            put("authorId", m.authorId)
                            put("createdAt", m.createdAt)
                        }
                    )
                }
            }
        )
        // Story history is kept (expired rows included) so the calendar can show past days and
        // the user's own export is complete; the `expiresAt` field tells a reader about expiry.
        val exportedStories = stories.all()
        root.put(
            "stories",
            JSONArray().apply {
                exportedStories.forEach { s ->
                    put(
                        JSONObject().apply {
                            put("id", s.id)
                            put("text", s.text)
                            put("backgroundIndex", s.backgroundIndex)
                            put("photoUri", s.photoUri ?: JSONObject.NULL)
                            put("authorId", s.authorId)
                            put("createdAt", s.createdAt)
                            put("expiresAt", s.expiresAt)
                            put("reaction", s.reaction ?: JSONObject.NULL)
                        }
                    )
                }
            }
        )
        root.put(
            "places",
            JSONArray().apply {
                places.list().forEach { p ->
                    put(
                        JSONObject().apply {
                            put("id", p.id)
                            put("name", p.name)
                            put("latitude", p.latitude)
                            put("longitude", p.longitude)
                            put("radiusMeters", p.radiusMeters)
                            put("active", p.active)
                            put("createdAt", p.createdAt)
                        }
                    )
                }
            }
        )
        // L-1: the v3 activity label lives in a separate guarded column; export it by id.
        val locationActivities = runCatching { locations.activitiesById(5_000) }.getOrDefault(emptyMap())
        root.put(
            "locations",
            JSONArray().apply {
                locations.history(5_000).forEach { l ->
                    put(
                        JSONObject().apply {
                            put("id", l.id)
                            put("latitude", l.latitude)
                            put("longitude", l.longitude)
                            put("accuracyMeters", l.accuracyMeters)
                            put("batteryPercent", l.batteryPercent ?: JSONObject.NULL)
                            put("createdAt", l.createdAt)
                            put("shared", l.shared)
                            put("activity", locationActivities[l.id] ?: JSONObject.NULL)
                        }
                    )
                }
            }
        )
        root.put(
            "checkins",
            JSONArray().apply {
                checkIns.all().forEach { c ->
                    put(
                        JSONObject().apply {
                            put("date", c.date.toString())
                            put("userId", c.userId)
                            put("value", c.value)
                            put("createdAt", c.createdAt)
                        }
                    )
                }
            }
        )
        // ------------------------------------------------------------ v3 additions
        // The export is user-initiated, so every stored value is included. `cycleShared`
        // records that this file was produced for the user, not that cycle data is shared
        // with the partner's care view (which is controlled by `sharingPaused`).
        val meta = runCatching { cycle.meta() }.getOrDefault(CycleMeta())
        root.put("cycleShared", false)
        root.put(
            "cycleMeta",
            JSONObject().apply {
                put("lastStart", meta.lastStart?.toString() ?: JSONObject.NULL)
                put("cycleLength", meta.cycleLength)
                put("periodLength", meta.periodLength)
                put("sharingPaused", meta.sharingPaused)
                // v4: the logged inclusive end of the last period (null when never recorded).
                put("periodEnd", meta.periodEnd?.toString() ?: JSONObject.NULL)
            }
        )
        root.put(
            "cycleDays",
            JSONArray().apply {
                cycle.allDays().forEach { entry ->
                    put(
                        JSONObject().apply {
                            put("date", entry.date.toString())
                            put("flow", entry.flow.name)
                            put("symptoms", JSONArray().apply { entry.symptoms.forEach { put(it) } })
                            put("notes", entry.notes)
                        }
                    )
                }
            }
        )
        root.put(
            "trips",
            JSONArray().apply {
                trips.list(1_000).forEach { trip ->
                    put(
                        JSONObject().apply {
                            put("id", trip.id)
                            put("title", trip.title)
                            put("note", trip.note)
                            put("startedAt", trip.startedAt)
                            put("endedAt", trip.endedAt ?: JSONObject.NULL)
                            put("coverUri", trip.coverUri ?: JSONObject.NULL)
                            put("createdAt", trip.createdAt)
                            put(
                                "places",
                                JSONArray().apply {
                                    trip.places.forEach { place ->
                                        put(
                                            JSONObject().apply {
                                                put("id", place.id)
                                                put("name", place.name)
                                                put("latitude", place.latitude)
                                                put("longitude", place.longitude)
                                                put("createdAt", place.createdAt)
                                            }
                                        )
                                    }
                                }
                            )
                        }
                    )
                }
            }
        )
        root.put(
            "pinnedStatus",
            pins.current()?.let { status ->
                JSONObject().apply {
                    put("text", status.text)
                    put("storyId", status.storyId ?: JSONObject.NULL)
                    put("updatedAt", status.updatedAt)
                }
            } ?: JSONObject.NULL
        )
        root.put(
            "countdowns",
            JSONArray().apply {
                countdownStore.list().forEach { countdown ->
                    put(
                        JSONObject().apply {
                            put("id", countdown.id)
                            put("label", countdown.label)
                            put("targetDate", countdown.targetDate.toString())
                            put("createdAt", countdown.createdAt)
                        }
                    )
                }
            }
        )
        // L-1: the inbox is user data too (v3 table); the export used to omit it entirely.
        // `outbox` stays excluded on purpose: it is an internal delivery queue.
        root.put(
            "inbox",
            JSONArray().apply {
                inbox.list(10_000).forEach { item ->
                    put(
                        JSONObject().apply {
                            put("id", item.id)
                            put("title", item.title)
                            put("body", item.body)
                            put("kind", item.kind.name)
                            put("createdAt", item.createdAt)
                            put("read", item.read)
                        }
                    )
                }
            }
        )
        // -------------------------------------------------- v6 phase-1 roadmap blocks
        // Thirteen new top-level keys (20 -> 33). Every block is runCatching-guarded so one
        // damaged row cannot abort the user's export, and every list is capped so a
        // pathological database cannot produce an unopenable JSON file. The export is
        // user-initiated: capsule letters are included, exactly like the rest of the data.
        root.put(
            "recipes",
            runCatching {
                JSONArray().apply {
                    recipeStore.list(1_000).forEach { recipe ->
                        put(
                            JSONObject().apply {
                                put("id", recipe.id)
                                put("title", recipe.title)
                                put("note", recipe.note)
                                put("servings", recipe.servings)
                                put("ingredients", JSONArray().apply { recipe.ingredients.forEach { put(it) } })
                                put("steps", JSONArray().apply { recipe.steps.forEach { put(it) } })
                                put("authorId", recipe.authorId)
                                put("createdAt", recipe.createdAt)
                            }
                        )
                    }
                }
            }.getOrElse { JSONArray() }
        )
        root.put(
            "mealPlan",
            runCatching {
                JSONArray().apply {
                    mealPlanStore.all(10_000).forEach { slot ->
                        put(
                            JSONObject().apply {
                                put("weekStart", slot.weekStart.toString())
                                put("dayIndex", slot.dayIndex)
                                put("meal", slot.meal.name)
                                put("recipeId", slot.recipeId ?: JSONObject.NULL)
                                put("label", slot.title)
                                put("createdAt", slot.createdAt)
                            }
                        )
                    }
                }
            }.getOrElse { JSONArray() }
        )
        root.put(
            "gifts",
            runCatching {
                // Every gift INCLUDING private ones (this is the user's own export), plus the
                // visibility flag so a reader can tell which ones never sync.
                JSONArray().apply {
                    giftStore.list(2_000).forEach { gift ->
                        put(
                            JSONObject().apply {
                                put("id", gift.id)
                                put("title", gift.title)
                                put("note", gift.note)
                                put("url", gift.url)
                                put("priceLabel", gift.priceLabel)
                                put("occasion", gift.occasion)
                                put("forDate", gift.forDate?.toString() ?: JSONObject.NULL)
                                put("visibility", gift.visibility.name)
                                put("state", gift.state.name)
                                put("authorId", gift.authorId)
                                put("imagePath", gift.imagePath ?: JSONObject.NULL)
                                put("createdAt", gift.createdAt)
                                put("updatedAt", gift.updatedAt)
                            }
                        )
                    }
                }
            }.getOrElse { JSONArray() }
        )
        // Nested like `trips[].places`: each party carries its own event log.
        root.put(
            "watchParty",
            runCatching {
                val events = partyStore.eventsByParty(5_000)
                JSONObject().put(
                    "parties",
                    JSONArray().apply {
                        partyStore.list(200).forEach { party ->
                            put(
                                JSONObject().apply {
                                    put("id", party.id)
                                    put("title", party.title)
                                    put("mediaRef", party.mediaRef)
                                    put("state", party.state.name)
                                    put("positionMs", party.positionMs)
                                    put("createdAt", party.createdAt)
                                    put("updatedAt", party.updatedAt)
                                    put(
                                        "events",
                                        JSONArray().apply {
                                            events[party.id].orEmpty().forEach { event ->
                                                put(
                                                    JSONObject().apply {
                                                        put("id", event.id)
                                                        put("seq", event.seq)
                                                        put("atMs", event.atMs)
                                                        put("actorId", event.actorId)
                                                        put("kind", event.kind.name)
                                                        put("positionMs", event.positionMs)
                                                        put("payload", event.payload)
                                                    }
                                                )
                                            }
                                        }
                                    )
                                }
                            )
                        }
                    }
                )
            }.getOrElse { JSONObject().put("parties", JSONArray()) }
        )
        root.put(
            "focus",
            runCatching {
                val config = focusStore.config()
                JSONObject().apply {
                    put(
                        "config",
                        JSONObject().apply {
                            put("workMs", config.workMs)
                            put("shortBreakMs", config.shortBreakMs)
                            put("longBreakMs", config.longBreakMs)
                            put("roundsBeforeLong", config.roundsBeforeLong)
                            put("goalRoundsPerDay", config.goalRoundsPerDay)
                        }
                    )
                    put(
                        "sessions",
                        JSONArray().apply {
                            focusStore.allSessions(5_000).forEach { session ->
                                put(
                                    JSONObject().apply {
                                        put("id", session.id)
                                        put("phase", session.phase.name)
                                        put("startedAt", session.startedAtMs)
                                        put("endedAt", session.endedAtMs ?: JSONObject.NULL)
                                        put("plannedMs", session.plannedMs)
                                        put("actualMs", session.actualMs)
                                        put("roundIndex", session.roundIndex)
                                        put("completed", session.completed)
                                        put("note", session.note)
                                        put("createdAt", session.createdAt)
                                    }
                                )
                            }
                        }
                    )
                }
            }.getOrElse { JSONObject() }
        )
        root.put(
            "pet",
            runCatching {
                JSONObject().apply {
                    put(
                        "state",
                        petStore.pet()?.let { pet ->
                            JSONObject().apply {
                                put("id", pet.id)
                                put("name", pet.name)
                                put("species", pet.species)
                                put("hunger", pet.hunger)
                                put("mood", pet.mood)
                                put("energy", pet.energy)
                                put("stage", pet.stage.name)
                                put("xp", pet.xp)
                                put("roomTheme", pet.roomTheme)
                                put("lastTickAt", pet.lastTickAtMs)
                                put("updatedAt", pet.updatedAt)
                            }
                        } ?: JSONObject.NULL
                    )
                    put(
                        "events",
                        JSONArray().apply {
                            petStore.events(500).forEach { event ->
                                put(
                                    JSONObject().apply {
                                        put("id", event.id)
                                        put("atMs", event.atMs)
                                        put("kind", event.kind.name)
                                        put("actorId", event.actorId)
                                        put("note", event.note)
                                        put("hungerDelta", event.hungerDelta)
                                        put("moodDelta", event.moodDelta)
                                        put("energyDelta", event.energyDelta)
                                        put("xpDelta", event.xpDelta)
                                    }
                                )
                            }
                        }
                    )
                }
            }.getOrElse { JSONObject() }
        )
        // Nested like `trips[].places`: every journey carries its answer steps.
        root.put(
            "journeys",
            runCatching {
                val steps = journeyStore.stepsByJourney()
                JSONArray().apply {
                    journeyStore.list(200).forEach { journey ->
                        put(
                            JSONObject().apply {
                                put("id", journey.id)
                                put("templateId", journey.templateId)
                                put("state", journey.state.name)
                                put("stepIndex", journey.stepIndex)
                                put("coolDownUntil", journey.coolDownUntilMs ?: JSONObject.NULL)
                                put("startedAt", journey.startedAtMs)
                                put("completedAt", journey.completedAtMs ?: JSONObject.NULL)
                                put("initiatorId", journey.initiatorId)
                                put(
                                    "steps",
                                    JSONArray().apply {
                                        steps[journey.id].orEmpty().forEach { step ->
                                            put(
                                                JSONObject().apply {
                                                    put("stepIndex", step.stepIndex)
                                                    put("answerSelf", step.answerSelf)
                                                    put("answerPartner", step.answerPartner)
                                                    put("completedAt", step.completedAtMs ?: JSONObject.NULL)
                                                }
                                            )
                                        }
                                    }
                                )
                            }
                        )
                    }
                }
            }.getOrElse { JSONArray() }
        )
        root.put(
            "affirmations",
            runCatching {
                JSONArray().apply {
                    journeyStore.affirmations(1_000).forEach { affirmation ->
                        put(
                            JSONObject().apply {
                                put("id", affirmation.id)
                                put("text", affirmation.text)
                                put("authorId", affirmation.authorId)
                                put("createdAt", affirmation.createdAt)
                            }
                        )
                    }
                }
            }.getOrElse { JSONArray() }
        )
        // Nested like `trips[].places`: each album carries its photo rows (paths, not bytes).
        root.put(
            "albums",
            runCatching {
                val items = albumStore.itemsByAlbum(2_000)
                JSONArray().apply {
                    albumStore.list(200).forEach { album ->
                        put(
                            JSONObject().apply {
                                put("id", album.id)
                                put("title", album.title)
                                put("coverItemId", album.coverItemId ?: JSONObject.NULL)
                                put("authorId", album.authorId)
                                put("createdAt", album.createdAt)
                                put("updatedAt", album.updatedAt)
                                put(
                                    "items",
                                    JSONArray().apply {
                                        items[album.id].orEmpty().forEach { item ->
                                            put(
                                                JSONObject().apply {
                                                    put("id", item.id)
                                                    put("path", item.filePath)
                                                    put("caption", item.caption)
                                                    put("takenAt", item.takenAtMs ?: JSONObject.NULL)
                                                    put("takenDay", item.takenDay?.toString() ?: JSONObject.NULL)
                                                    put("width", item.width)
                                                    put("height", item.height)
                                                }
                                            )
                                        }
                                    }
                                )
                            }
                        )
                    }
                }
            }.getOrElse { JSONArray() }
        )
        root.put(
            "capsules",
            runCatching {
                // Letters are included: the export is user-initiated and goes to the user.
                JSONArray().apply {
                    capsuleStore.all(1_000).forEach { capsule ->
                        put(
                            JSONObject().apply {
                                put("id", capsule.id)
                                put("title", capsule.title)
                                put("letter", capsule.letter)
                                put("unlockDate", capsule.unlockDate.toString())
                                put("unlockAtMs", capsule.unlockAtMs)
                                put("unlockZone", capsule.unlockZone)
                                put("mediaPath", capsule.mediaPath ?: JSONObject.NULL)
                                put("mediaKind", capsule.mediaKind.name)
                                put("authorId", capsule.authorId)
                                put("createdAt", capsule.createdAt)
                                put("openedAt", capsule.openedAtMs ?: JSONObject.NULL)
                            }
                        )
                    }
                }
            }.getOrElse { JSONArray() }
        )
        root.put(
            "songs",
            runCatching {
                JSONArray().apply {
                    songStore.all(2_000).forEach { song ->
                        put(
                            JSONObject().apply {
                                put("id", song.id)
                                put("date", song.date.toString())
                                put("title", song.title)
                                put("artist", song.artist)
                                put("note", song.note)
                                put("mediaRef", song.mediaRef)
                                put("authorId", song.authorId)
                                put("createdAt", song.createdAt)
                            }
                        )
                    }
                }
            }.getOrElse { JSONArray() }
        )
        root.put(
            "postcards",
            runCatching {
                JSONArray().apply {
                    postcardStore.all(2_000).forEach { postcard ->
                        put(
                            JSONObject().apply {
                                put("id", postcard.id)
                                put("kind", postcard.kind.name)
                                put("durationMs", postcard.durationMs)
                                put("waveform", JSONArray().apply { postcard.waveform.forEach { put(it) } })
                                put("mediaPath", postcard.mediaPath)
                                put("thumbPath", postcard.thumbPath ?: JSONObject.NULL)
                                put("caption", postcard.caption)
                                put("createdAt", postcard.createdAt)
                                put("openedAt", postcard.openedAtMs ?: JSONObject.NULL)
                            }
                        )
                    }
                }
            }.getOrElse { JSONArray() }
        )
        root.put(
            "lockScreen",
            runCatching {
                val lockPrefs = lockScreenStore.prefs()
                JSONObject().apply {
                    put("mask", lockPrefs.mask)
                    put("updatedAt", lockPrefs.updatedAtMs)
                }
            }.getOrElse { JSONObject() }
        )
        // -------------------------------------------------- v1.1: doodle canvas
        // The export carries the metadata and the absolute path, never the bytes (same rule as
        // albums). Guarded so a damaged canvas preference cannot abort the whole export.
        root.put(
            "doodles",
            runCatching { App.instance.canvasExportArray() }.getOrElse { JSONArray() },
        )
        // ------------------------------------------------------------ beta modules
        // Money, chores, shared lists, question decks, love languages and game night all keep
        // their records in one private JSON preference store, grouped as module -> key -> object.
        // The export already carries every other local record, so the beta store is attached
        // whole (it contains only the user's own values). Guarded: a damaged preference must
        // degrade to an empty object rather than abort the export.
        root.put(
            "beta",
            runCatching { App.instance.betaExportJson() }.getOrDefault(JSONObject()),
        )
        return root.toString(2)
    }

    fun deleteAllLocalData() {
        // SEC-01: preferences are cleared even if the database step fails, so the session and
        // the encrypted token can never survive an attempted wipe. Callers use
        // App.wipeAllData(), which also removes files, the database file and Keystore keys.
        runCatching { db.wipe() }
            .onFailure { com.pairspace.app.core.Logx.w("Could not empty the database tables", it) }
        settings.clearAll()
    }

    companion object {
        /** How long an expired story is kept so the memory calendar can still show its day. */
        const val STORY_RETENTION_MS = 365L * 24L * 60L * 60L * 1_000L

        /**
         * The local stand-in for the partner's answer on an EACH step before LAN sync ships.
         * Stored encrypted by `JourneyDao`; never shown as the partner's words in the UI.
         */
        const val SIMULATED_PARTNER_ANSWER = "Answered on the other phone (simulated)"
    }
}



