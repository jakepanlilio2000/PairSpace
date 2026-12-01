// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.data

import com.pairspace.app.App
import com.pairspace.app.core.Clock
import com.pairspace.app.core.Crypto
import com.pairspace.app.core.Ids
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.core.Validation
import com.pairspace.app.domain.CheckIn
import com.pairspace.app.domain.Couple
import com.pairspace.app.domain.Countdown
import com.pairspace.app.domain.CycleDayEntry
import com.pairspace.app.domain.CycleMath
import com.pairspace.app.domain.CycleMeta
import com.pairspace.app.domain.CyclePhase
import com.pairspace.app.domain.Days
import com.pairspace.app.domain.FlowIntensity
import com.pairspace.app.domain.Gender
import com.pairspace.app.domain.InboxItem
import com.pairspace.app.domain.InboxKind
import com.pairspace.app.domain.LocalPartnerBrain
import com.pairspace.app.domain.LocationPoint
import com.pairspace.app.domain.Memory
import com.pairspace.app.domain.Message
import com.pairspace.app.domain.MessageKind
import com.pairspace.app.domain.MessageState
import com.pairspace.app.domain.Partner
import com.pairspace.app.domain.PlaceAlert
import com.pairspace.app.domain.RelationshipType
import com.pairspace.app.domain.Story
import com.pairspace.app.domain.User
import com.pairspace.app.providers.StorageProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.YearMonth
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
    }
}



