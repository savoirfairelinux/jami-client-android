/*
 * Copyright (C) 2004-2026 Savoir-faire Linux Inc.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package net.jami.services

import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.PublishSubject
import net.jami.daemon.JamiService
import net.jami.daemon.StringMap
import net.jami.daemon.VectMap
import net.jami.model.Call
import net.jami.model.Call.CallStatus
import net.jami.model.Call.Direction
import net.jami.model.Conference
import net.jami.model.Conversation
import net.jami.model.Conference.ParticipantInfo
import net.jami.model.ContactViewModel
import net.jami.model.Media
import net.jami.model.Profile
import net.jami.model.Uri
import net.jami.utils.Log
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService

abstract class CallService(
    private val mExecutor: ScheduledExecutorService,
    val mContactService: ContactService,
    val mAccountService: AccountService,
    val mDeviceRuntimeService: DeviceRuntimeService
) {
    private val calls: MutableMap<String, Call> = HashMap()
    // ConcurrentHashMap: mutated by daemon callbacks while hasActiveCalls()/currentConferences()
    // iterate it from another thread, so its iterator must not throw on concurrent edits.
    private val conferences: MutableMap<String, Conference> = ConcurrentHashMap()
    private val conferenceInfoLoaders = ConcurrentHashMap<String, ConferenceInfoLoader>()
    private val callSubject = PublishSubject.create<Call>()
    private val conferenceSubject = PublishSubject.create<Conference>()

    val confsUpdates: Observable<Conference>
        get() = conferenceSubject

    val callsUpdates: Observable<Call>
        get() = callSubject

    fun currentConferences(): List<Conference> =
        synchronized(calls) {
            conferences.values.filter { it.state == CallStatus.CURRENT }
        }

    /** Returns true if any call or conference is active or pending (not yet terminated). */
    fun hasActiveCalls(): Boolean =
        synchronized(calls) {
            // A null conference state means it is still being set up: treat as non-terminal.
            calls.values.any { !it.callStatus.isOver } ||
                conferences.values.any { it.state?.isOver != true }
        }

    private fun getConfCallUpdates(conf: Conference): Observable<Conference> =
        conferenceSubject
            .filter { c -> c == conf }
            .startWithItem(conf)
            .map(Conference::participants)
            .switchMap { list: List<Call> -> Observable.fromIterable(list)
                    .flatMap { call: Call -> callSubject.filter { c -> c == call } } }
            .map { conf }
            .startWithItem(conf)

    fun getConfUpdates(confId: String): Observable<Conference> {
        return calls[confId]?.let { getConfUpdates(it) }
            ?: conferences[confId]?.let { getConfUpdates(it) }
            ?: Observable.error(IllegalArgumentException())
    }

    /*public Observable<Boolean> getConnectionUpdates() {
        return connectionSubject
                .map(i -> i > 0)
                .distinctUntilChanged();
    }*/
    private fun updateConnectionCount() {
        //connectionSubject.onNext(currentConnections.size() - 2*currentCalls.size());
    }

    fun setIsComposing(accountId: String?, uri: String?, isComposing: Boolean) {
        mExecutor.execute { JamiService.setIsComposing(accountId, uri, isComposing) }
    }

    fun conferenceInfosUpdated(confId: String, info: List<Map<String, String>>) {
        Log.w(TAG, "conferenceInfosUpdated $confId $info")

        val conference = getConference(confId)
        if (conference != null) {
            val account = mAccountService.getAccount(conference.accountId) ?: return
            val loader = synchronized(conferenceInfoLoaders) {
                if (conferences[confId] !== conference)
                    return
                conferenceInfoLoaders.getOrPut(confId) {
                    ConferenceInfoLoader(
                        Schedulers.from(mExecutor),
                        { newInfo ->
                            if (conferences[confId] === conference) {
                                conference.isModerator = newInfo.any { it.contact.contact.isUser && it.isModerator }
                                conference.setInfo(newInfo)
                            }
                        },
                        { error -> Log.w(TAG, "Unable to load conference info for $confId", error) }
                    )
                }
            }
            loader.update(Observable.defer {
                val participants = info.mapNotNull { i ->
                    val uri = i["uri"]!!
                    val contactUri = if (uri.isEmpty()) Uri.fromId(account.username!!) else Uri.fromString(uri)
                    val call = if (uri.isEmpty()) null else conference.findCallByContact(contactUri)
                    val contact = call?.contact ?: account.getContactFromCache(contactUri)
                    val placeholder = ParticipantInfo(call, ContactViewModel(contact, Profile.EMPTY_PROFILE), i)
                    if (placeholder.isEmpty) {
                        Log.w(TAG, "onConferenceInfoUpdated: ignoring empty entry $i")
                        null
                    } else {
                        // A name lookup can complete on the daemon thread delivering this callback.
                        mContactService.observeContact(call?.account ?: account.accountId, contact, false)
                            .map { ParticipantInfo(call, it, i) }
                            .doOnError { error ->
                                Log.w(TAG, "Unable to load conference participant $contactUri", error)
                            }
                            .onErrorReturnItem(placeholder)
                            .startWithItem(placeholder)
                    }
                }
                if (participants.isEmpty()) {
                    Observable.just(emptyList())
                } else {
                    Observable.combineLatest(participants) { values ->
                        values.map { it as ParticipantInfo }
                    }
                }
            })
        } else {
            Log.w(TAG, "onConferenceInfoUpdated is unable to find conference $confId")
        }
    }

    fun setConfMaximizedParticipant(accountId: String, confId: String, uri: Uri) {
        mExecutor.execute {
            JamiService.setActiveParticipant(accountId, confId, uri.rawRingId)
            JamiService.setConferenceLayout(accountId, confId, 1)
        }
    }

    fun setConfGridLayout(accountId: String, confId: String) {
        mExecutor.execute { JamiService.setConferenceLayout(accountId, confId, 0) }
    }

    fun remoteRecordingChanged(callId: String, peerNumber: Uri, state: Boolean) {
        Log.w(TAG, "remoteRecordingChanged $callId $peerNumber $state")
        var conference = getConference(callId)
        val call: Call?
        if (conference == null) {
            call = calls[callId]
            if (call != null) {
                conference = getConference(call)
            }
        } else {
            call = conference.firstCall
        }
        val account = if (call == null) null else mAccountService.getAccount(call.account)
        val contact = account?.getContactFromCache(peerNumber)
        if (conference != null && contact != null) {
            conference.setParticipantRecording(contact, state)
        }
    }

    private class ConferenceEntity(var conference: Conference)

    private fun getConferenceHost(call: Call): Conference =
        if (call.conversationUri == null) {
            getConference(call)
        } else {
            val conference = conferences.values.firstOrNull { it.conversationId == call.conversationUri.rawRingId } ?: throw IllegalArgumentException()
            Log.w(TAG, "getConferenceHost ${call.conversationUri} confId:${conference.id}")
            call.confId = conference.id
            conference.hostCall = call
            // Sync to current conf state so CallConnection gets CAPABILITY_HOLD immediately
            call.setCallState(conference.hostConfState)
            callSubject.onNext(call)
            conference
        }

    fun getConfUpdates(call: Call): Observable<Conference> = if (call.id == null && call.conversationUri != null)
        getConfUpdates(getConferenceHost(call))
        else getConfUpdates(getConference(call))

    private fun getConfUpdates(conference: Conference): Observable<Conference> {
        Log.w(TAG, "getConfUpdates ${conference.id}")
        val conferenceEntity = ConferenceEntity(conference)
        return conferenceSubject
            .startWithItem(conference)
            .filter { conf: Conference ->
                Log.w(TAG, "getConfUpdates filter " + conf.id + " " + conf.participants.size + " (tracked " + conferenceEntity.conference.id + " " + conferenceEntity.conference.participants.size + ")")
                if (conf == conferenceEntity.conference) {
                    return@filter true
                }
                if (conf.contains(conferenceEntity.conference.id)) {
                    Log.w(TAG, "Switching tracked conference (up) to " + conf.id)
                    conferenceEntity.conference = conf
                    return@filter true
                }
                if (conf.isDowngradeOf(conferenceEntity.conference)) {
                    Log.w(TAG, "Switching tracked conference (down) to " + conf.id)
                    conferenceEntity.conference = conf
                    return@filter true
                }
                false
            }
            .switchMap { conf: Conference -> getConfCallUpdates(conf) }
    }

    private fun getCallUpdates(call: Call): Observable<Call> =
        callSubject.filter { c: Call -> c == call }
            .startWithItem(call)
            .takeWhile { c: Call -> c.callStatus !== CallStatus.OVER }


    /** Use a system API, if available, to request to start a call. */
    open class SystemCall(val allowed: Boolean) {
        open fun setCall(call: Call?) {
            call?.setSystemConnection(null)
        }
    }

    open fun requestPlaceCall(
        accountId: String,
        conversationUri: Uri?,
        contactUri: Uri,
        hasVideo: Boolean
    ): Single<SystemCall> = CALL_ALLOWED

    open fun requestIncomingCall(
        call: Call
    ): Single<SystemCall> = CALL_ALLOWED

    fun placeAddParticipantCallObservable(accountId: String, conversationUri: Uri?, number: Uri, hasVideo: Boolean): Observable<Call> =
        // Add-participant calls intentionally bypass Telecom; resolve systemConnection here since no
        // Telecom Connection will be created, preventing downstream call-state processing from hanging.
        placeCall(accountId, conversationUri, number, hasVideo)
            .doOnSuccess { call -> call.setSystemConnection(CALL_ALLOWED_VAL) }
            .flatMapObservable { call: Call -> getCallUpdates(call) }

    fun placeCallIfAllowed(
        account: String, conversationUri: Uri?, numberUri: Uri, hasVideo: Boolean
    ): Single<Call> = Single.defer {
        requireCallPermission(account, conversationUri, numberUri)
        // Need to check if the call is allowed by system before placing it.
        requestPlaceCall(account, conversationUri, numberUri, hasVideo)
            .onErrorReturnItem(CALL_ALLOWED_VAL) // Fallback to not block the call.
            .flatMap { result: SystemCall ->
                if (!result.allowed)
                    Single.error(SecurityException())
                else
                    placeCall(account, conversationUri, numberUri, hasVideo)
                        .doOnSuccess { result.setCall(it) }
                        .doOnError { result.setCall(null) }
            }
    }

    private fun requireCallPermission(accountId: String, conversationUri: Uri?, numberUri: Uri) {
        val conversationId = when {
            numberUri.isSwarm -> numberUri.rawRingId
            numberUri.isRendezvous -> numberUri.uri.removePrefix(Uri.RENDEZVOUS_SCHEME).substringBefore('/')
            conversationUri?.isSwarm == true -> conversationUri.rawRingId
            else -> mAccountService.getAccount(accountId)?.getByUri(numberUri)
                ?.takeIf { it.isSwarm }?.uri?.rawRingId
        }
        if (conversationId != null)
            AccountService.requireConversationPermission(
                accountId, conversationId, Conversation.Permission.Call, Conversation.Permission.HostConference)
    }

    private fun placeCall(
        account: String, conversationUri: Uri?, numberUri: Uri, hasVideo: Boolean
    ): Single<Call> =
        Single.fromCallable<Call> {
            requireCallPermission(account, conversationUri, numberUri)
            Log.i(TAG, "placeCall() account=$account conversationUri=$conversationUri numberUri=$numberUri hasVideo=$hasVideo")

            // Create a media list with audio and video (optional).
            val mediaList =
                if (hasVideo) listOf(Media.DEFAULT_AUDIO, Media.DEFAULT_VIDEO)
                else listOf(Media.DEFAULT_AUDIO)
            val mediaMap = VectMap().apply {
                mediaList.let {
                    reserve(it.size)
                    it.map { media -> this.add(media.toMap()) }
                }
            }

            val callId = JamiService.placeCallWithMedia(account, numberUri.uri, mediaMap)

            if (callId.isEmpty()) {
                if ((numberUri.isSwarm || numberUri.isRendezvous) && conversationUri?.isSwarm == true) {
                    return@fromCallable Call(account, null, numberUri, false, conversationUri)
                        .apply { setMediaList(mediaList) }
                } else {
                    throw IllegalStateException("Call ID is empty")
                }
            }

            // Add the call to the list.
            addCall(account, callId, numberUri, Direction.OUTGOING, mediaList, if (conversationUri?.isSwarm == true) conversationUri else null)
        }.subscribeOn(Schedulers.from(mExecutor))

    fun refuse(accountId:String, callId: String) {
        mExecutor.execute {
            Log.i(TAG, "refuse() running… $callId")
            JamiService.refuse(accountId, callId)
            JamiService.hangUp(accountId, callId)
        }
    }

    fun accept(accountId:String, callId: String, hasVideo: Boolean = false, videoSource: String? = null) {
        mExecutor.execute {
            Log.i(TAG, "accept() running… $callId")
            val call = calls[callId] ?: return@execute
            val mediaList = acceptedMedia(call.mediaList, hasVideo, videoSource)
            val vectMapMedia = mediaList.mapTo(VectMap().apply { reserve(mediaList.size) }) { it.toMap() }

            JamiService.acceptWithMedia(accountId, callId, vectMapMedia)
        }
    }

    fun hangUp(accountId:String, callId: String) {
        mExecutor.execute {
            Log.i(TAG, "hangUp() running… $callId")
            JamiService.hangUp(accountId, callId)
        }
    }

    fun muteStream(
        accountId: String, confId: String, peerId: String, deviceId: String, mute: Boolean
    ) {
        mExecutor.execute {
            Log.i(TAG, "mute stream… peerId:$peerId deviceId:$deviceId")
            JamiService.muteStream(accountId, confId, peerId, deviceId, "", mute)
        }
    }

    fun hangupParticipant(accountId:String, confId: String, peerId: String, deviceId: String = "") {
        mExecutor.execute {
            Log.i(TAG, "hangup participant… $peerId")
            JamiService.hangupParticipant(accountId, confId, peerId, deviceId)
        }
    }

    fun raiseHand(accountId: String, confId: String, peerId: String, state: Boolean, deviceId:String?){
        mExecutor.execute {
            Log.i(TAG, "participant $peerId raise hand…")
            JamiService.raiseHand(accountId, confId, peerId, deviceId ?: "", state)
        }
    }

    fun holdCallOrConference(conf: Conference) {
        if (conf.isSimpleCall)
            hold(conf.accountId, conf.id)
        else
            holdConference(conf.accountId, conf.id)
    }

    fun resumeCallOrConference(conf: Conference) {
        if (conf.isSimpleCall) {
            resume(conf.accountId, conf.id)
        } else {
            if (conf.state == CallStatus.CURRENT) {
                return
            }
            resumeConference(conf.accountId, conf.id)
        }
    }

    fun hold(call: Call) {
        if (call.id != null) {
            hold(call.account, call.id)
        } else if (call.confId != null) {
            holdConference(call.account, call.confId!!)
        }
    }

    fun hold(accountId:String, callId: String) {
        mExecutor.execute {
            Log.i(TAG, "hold() running… $callId")
            JamiService.hold(accountId, callId)
        }
    }

    fun resume(call: Call) {
        if (call.id != null) {
            resume(call.account, call.id)
        } else if (call.confId != null) {
            if (call.callStatus == CallStatus.CURRENT) {
                return
            }
            resumeConference(call.account, call.confId!!)
        }
    }

    fun resume(accountId:String, callId: String) {
        mExecutor.execute {
            Log.i(TAG, "resume() running… $callId")
            JamiService.resume(accountId, callId)
        }
    }

    fun muteRingTone(mute: Boolean) {
        Log.d(TAG, "${if (mute) "Muting." else "Unmuting."} ringtone.")
        JamiService.muteRingtone(mute)
    }

    fun restartAudioLayer() {
        mExecutor.execute {
            Log.i(TAG, "restartAudioLayer() running…")
            JamiService.setAudioPlugin(JamiService.getCurrentAudioOutputPlugin())
        }
    }

    fun setAudioExtension(audioExtension: String) {
        mExecutor.execute {
            Log.i(TAG, "setAudioExtension() running…")
            JamiService.setAudioPlugin(audioExtension)
        }
    }

    val currentAudioOutputExtension: String?
        get() {
            try {
                return mExecutor.submit<String> {
                    Log.i(TAG, "getCurrentAudioOutputExtension() running…")
                    JamiService.getCurrentAudioOutputPlugin()
                }.get()
            } catch (e: Exception) {
                Log.e(TAG, "Error running getCallDetails()", e)
            }
            return null
        }

    fun playDtmf(key: String) {
        mExecutor.execute {
            Log.i(TAG, "playDTMF() running… $key")
            JamiService.playDTMF(key)
        }
    }

    fun setMuted(mute: Boolean) {
        mExecutor.execute {
            Log.i(TAG, "muteCapture() running…")
            JamiService.muteCapture(mute)
        }
    }

    fun setLocalMediaMuted(accountId:String, callId: String, mediaType: String, mute: Boolean) {
        mExecutor.execute {
            Log.i(TAG, "muteCapture() running…")
            JamiService.muteLocalMedia(accountId, callId, mediaType, mute)
        }
    }

    val isCaptureMuted: Boolean
        get() = JamiService.isCaptureMuted()

    fun transfer(accountId:String, callId: String, to: String) {
        mExecutor.execute {
            Log.i(TAG, "transfer() thread running…")
            if (JamiService.transfer(accountId, callId, to)) {
                Log.i(TAG, "OK")
            } else {
                Log.i(TAG, "NOT OK")
            }
        }
    }

    fun attendedTransfer(accountId:String, transferId: String, targetID: String) {
        mExecutor.execute {
            Log.i(TAG, "attendedTransfer() thread running…")
            if (JamiService.attendedTransfer(accountId, transferId, targetID)) {
                Log.i(TAG, "OK")
            } else {
                Log.i(TAG, "NOT OK")
            }
        }
    }

    var recordPath: String?
        get() {
            try {
                return mExecutor.submit<String> { JamiService.getRecordPath() }.get()
            } catch (e: Exception) {
                Log.e(TAG, "Error running isCaptureMuted()", e)
            }
            return null
        }
        set(path) {
            mExecutor.execute { JamiService.setRecordPath(path) }
        }

    fun toggleRecordingCall(accountId:String, callId: String): Boolean {
        mExecutor.execute { JamiService.toggleRecording(accountId, callId) }
        return false
    }

    fun startRecordedFilePlayback(filepath: String): Boolean {
        mExecutor.execute { JamiService.startRecordedFilePlayback(filepath) }
        return false
    }

    fun stopRecordedFilePlayback() {
        mExecutor.execute { JamiService.stopRecordedFilePlayback() }
    }

    fun sendTextMessage(accountId: String, callId: String, msg: String) {
        mExecutor.execute {
            Log.i(TAG, "sendTextMessage() thread running…")
            val messages = StringMap().apply { setUnicode("text/plain", msg) }
            JamiService.sendTextMessage(accountId, callId, messages, "", false)
        }
    }

    fun sendAccountTextMessage(accountId: String, to: String, msg: String, flags: Int = 0): Single<Long> =
        Single.fromCallable {
            Log.i(TAG, "sendAccountTextMessage() running… $accountId $to $msg")
            JamiService.sendAccountTextMessage(accountId, to, StringMap().apply {
                setUnicode("text/plain", msg)
            }, flags)
        }.subscribeOn(Schedulers.from(mExecutor))

    private fun addCall(accountId: String, callId: String, from: Uri, direction: Direction, media: List<Media>, conversationUri: Uri? = null): Call =
        synchronized(calls) {
            calls.getOrPut(callId) {
                val account = mAccountService.getAccount(accountId)!!
                val contact = mContactService.findContact(account, from)
                val conversationUri = conversationUri ?: contact.conversationUri.blockingFirst()
                val conversation =
                    if (conversationUri == from) account.getByUri(from) else account.getSwarm(conversationUri.rawRingId)
                Call(callId, from.uri, accountId, conversation, contact, direction)
            }.apply { setMediaList(media) }
        }

    private fun addConference(call: Call): Conference {
        val confId = call.confId ?: call.id!!
        var conference = conferences[confId]
        if (conference == null) {
            conference = Conference(call)
            conferences[confId] = conference
            conferenceSubject.onNext(conference)
        }
        return conference
    }

    private fun parseCallState(accountId: String, callId: String, newState: String, callDetails: Map<String, String>): Call? {
        val callState = CallStatus.fromString(newState)
        val call = calls[callId]
        if (call != null) {
            call.setCallState(callState)
            call.setDetails(callDetails)
            return call
        } else if (callState !== CallStatus.OVER && callState !== CallStatus.FAILURE) {
            val call = Call(callId, callDetails)
            call.setCallState(callState)
            val account = mAccountService.getAccount(call.account) ?: return null
            val contact = mContactService.findContact(account, call.peerUri)
            call.contact = contact
            Log.w(TAG, "parseCallState " + contact + " " + contact.conversationUri.blockingFirst())
            calls[callId] = call
            updateConnectionCount()
            return call
        }
        return null
    }

    fun connectionUpdate(id: String?, state: Int) {
        // Log.d(TAG, "connectionUpdate: " + id + " " + state);
        /*switch(state) {
            case 0:
                currentConnections.add(id);
                break;
            case 1:
            case 2:
                currentConnections.remove(id);
                break;
        }
        updateConnectionCount();*/
    }

    fun callStateChanged(accountId: String, callId: String, newState: String, detailCode: Int) {
        val callDetails = JamiService.getCallDetails(accountId, callId)
        Log.d(TAG, "call state changed: $callId, $newState, $detailCode")
        try {
            synchronized(calls) {
                parseCallState(accountId, callId, newState, callDetails)?.let { call ->
                    if (newState == "INCOMING") {
                        Log.d(TAG, "call state changed: ignoring ringing call, waiting for signal")
                        return
                    }
                    callSubject.onNext(call)
                    if (call.callStatus === CallStatus.OVER) {
                        calls.remove(call.id)
                        removeConference(call.id)
                        updateConnectionCount()
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Exception during state change: ", e)
        }
    }

    fun audioMuted(callId: String, muted: Boolean) {
        val call = calls[callId]
        if (call != null) {
            call.isAudioMuted = muted
            if (call.callStatus == CallStatus.CURRENT)
                callSubject.onNext(call)
        } else {
            conferences[callId]?.let { conf ->
                conf.isAudioMuted = muted
                conferenceSubject.onNext(conf)
            }
        }
    }

    fun videoMuted(callId: String, muted: Boolean) {
        calls[callId]?.let { call ->
            call.isVideoMuted = muted
            if (call.callStatus == CallStatus.CURRENT)
                callSubject.onNext(call)
        }
        conferences[callId]?.let { conf ->
            conf.isVideoMuted = muted
            conferenceSubject.onNext(conf)
        }
    }

    fun incomingCall(accountId: String, callId: String, from: String, mediaList: VectMap?) {
        Log.d(TAG, "incoming call: $accountId, $callId, $from")
        val nMediaList = mediaList ?: emptyList()
        val medias = nMediaList.mapTo(ArrayList(nMediaList.size)) { mediaMap -> Media(mediaMap) }
        val call = addCall(accountId, callId, Uri.fromStringWithName(from).first, Direction.INCOMING, medias)
        callSubject.onNext(call)
        updateConnectionCount()
    }

    fun mediaChangeRequested(accountId: String, callId: String, mediaList: VectMap) {
        calls[callId]?.let { call ->
            if (!call.hasActiveMedia(Media.MediaType.MEDIA_TYPE_VIDEO)) {
                for (e in mediaList) {
                    if (e[Media.MEDIA_TYPE_KEY] == MEDIA_TYPE_VIDEO)
                        e[Media.MUTED_KEY] = true.toString()
                }
            }
            for (e in mediaList) {
                if (e[Media.MEDIA_TYPE_KEY] == MEDIA_TYPE_AUDIO)
                    e[Media.MUTED_KEY] = call.isAudioMuted.toString()
            }
            JamiService.answerMediaChangeRequest(accountId, callId, mediaList)
        }
    }

    fun mediaNegotiationStatus(callId: String, event: String, ml: VectMap) {
        val media = ml.mapTo(ArrayList(ml.size)) { media -> Media(media) }
        val call = synchronized(calls) {
            calls[callId]?.apply {
                setMediaList(media)
            }
        }
        callSubject.onNext(call ?: return)
    }

    /**
     * Replaces the current video media with a given source.
     * Creates the video media if none exists.
     * @param conf The conference to request a video media change on.
     * @param uri The URI for the source.
     * @param mute Whether to mute or unmute the source.
     */
    fun replaceVideoMedia(conf: Conference, uri: String, mute: Boolean) {
        val call = conf.firstCall ?: conf.hostCall ?: return
        val mediaList = call.mediaList
        var videoExists = false
        val proposedMediaList = mediaList.map {
            if(it.mediaType == Media.MediaType.MEDIA_TYPE_VIDEO) {
                videoExists = true
                it.copy(source = uri, isMuted = mute)
            } else {
                it
            }
        } as MutableList
        if(!videoExists)
            proposedMediaList.add(Media.DEFAULT_VIDEO.copy(source = uri))

        mExecutor.execute {
            JamiService.requestMediaChange(
                call.account,
                conf.id,
                proposedMediaList.mapTo(VectMap().apply {
                    reserve(proposedMediaList.size)
                }) { it.toMap() }
            )

            if (call == conf.hostCall) {
                call.setMediaList(proposedMediaList)
            }
            conferenceSubject.onNext(conf)
        }
    }

    fun incomingMessage(accountId: String, callId: String, from: String, messages: Map<String, String>) {
        val call = calls[callId]
        if (call == null) {
            Log.w(TAG, "incomingMessage: unknown call or no message: $callId $from")
            return
        }
        if (messages.containsKey(MIME_TEXT_PLAIN)) {
            mAccountService.incomingAccountMessage(accountId, null, callId, from, messages)
        }
    }

    fun recordPlaybackFilepath(id: String, filename: String) {
        Log.d(TAG, "recordPlaybackFilepath: $id, $filename")
        // todo needs more explanations on that
    }

    fun onRtcpReportReceived(callId: String) {
        Log.i(TAG, "onRtcpReportReceived: $callId")
    }

    fun joinParticipant(accountId: String, selCallId: String, account2Id: String, dragCallId: String): Single<Boolean> {
        return Single.fromCallable { JamiService.joinParticipant(accountId, selCallId, account2Id, dragCallId) }
            .subscribeOn(Schedulers.from(mExecutor))
    }

    fun addParticipant(accountId: String, callId: String, account2Id: String, confId: String) {
        mExecutor.execute { JamiService.addParticipant(accountId, callId, account2Id, confId) }
    }

    fun addMainParticipant(accountId: String, confId: String) {
        mExecutor.execute { JamiService.addMainParticipant(accountId, confId) }
    }

    fun detachParticipant(accountId: String, callId: String) {
        mExecutor.execute { JamiService.detachParticipant(accountId, callId) }
    }

    fun joinConference(accountId: String, selConfId: String, account2Id: String, dragConfId: String) {
        mExecutor.execute { JamiService.joinConference(accountId, selConfId, account2Id, dragConfId) }
    }

    fun hangUpConference(accountId: String, confId: String) {
        Log.i(TAG, "hangUpConference() running… $confId")
        mExecutor.execute { JamiService.hangUpConference(accountId, confId) }
    }

    fun holdConference(accountId: String, confId: String) {
        mExecutor.execute { JamiService.holdConference(accountId, confId) }
    }

    fun resumeConference(accountId: String, confId: String) {
        mExecutor.execute { JamiService.resumeConference(accountId, confId) }
    }

    private fun getConference(call: Call): Conference = addConference(call)

    fun getConference(id: String): Conference? = conferences[id]

    private fun removeConference(id: String?): Conference? {
        if (id == null)
            return null
        val (conference, loader) = synchronized(conferenceInfoLoaders) {
            conferences.remove(id) to conferenceInfoLoaders.remove(id)
        }
        loader?.dispose()
        return conference
    }

    fun conferenceCreated(accountId: String, conversationId: String, confId: String) {
        Log.d(TAG, "conference created: $confId $conversationId")
        val conf = conferences.getOrPut(confId) { Conference(accountId, confId) }
        if (conversationId.isNotEmpty())
            conf.conversationId = conversationId
        val participants = JamiService.getParticipantList(accountId, confId)
        val map = JamiService.getConferenceDetails(accountId, confId)
        conf.setState(map["STATE"]!!)
        for (callId in participants) {
            calls[callId]?.let { call ->
                Log.d(TAG, "conferenceCreated: adding participant $callId ${call.contact}")
                call.confId = confId
                conf.addParticipant(call)
            }
            removeConference(callId)
        }
        if (conversationId.isNotEmpty())
            mAccountService.getAccount(accountId)?.let { account ->
                val conversation = account.getSwarm(conversationId)
                //call.conversation = conversation
                conversation?.addConference(conf)
            }
        conf.hostCall?.let {
            it.setCallState(conf.hostConfState)
            callSubject.onNext(it)
        }
        conferenceSubject.onNext(conf)
    }

    fun conferenceRemoved(accountId: String, confId: String) {
        Log.d(TAG, "conferenceRemoved: $confId")
        removeConference(confId)?.let { conf ->
            for (call in conf.participants) {
                call.confId = null
            }
            conf.removeParticipants()
            // Null hostCall BEFORE callSubject.onNext so that onCallStateChange (which runs
            // synchronously on the same thread) sees hostCall==null and triggers removeConference.
            val hostCall = conf.hostCall
            conf.hostCall = null
            hostCall?.let {
                it.setCallState(CallStatus.OVER)
                callSubject.onNext(it)
            }
            conf.conversationId?.let { conversationId ->
                mAccountService.getAccount(accountId)
                    ?.getSwarm(conversationId)
                    ?.removeConference(conf)
            }
            conferenceSubject.onNext(conf)
        }
    }

    fun conferenceChanged(accountId: String, confId: String, state: String) {
        Log.d(TAG, "conferenceChanged: $confId, $state")
        try {
            val participants: Set<String> = JamiService.getParticipantList(accountId, confId).toHashSet()

            val conf = conferences.getOrPut(confId) { Conference(accountId, confId) }
            conf.setState(state)
            // Add new participants
            for (callId in participants) {
                if (!conf.contains(callId)) {
                    calls[callId]?.let { call ->
                        Log.d(TAG, "conferenceChanged: adding participant " + callId + " " + call.contact)
                        call.confId = confId
                        conf.addParticipant(call)
                    }
                    removeConference(callId)
                }
            }

            // Remove participants
            val calls = conf.participants
            var removed = false
            val i = calls.iterator()
            while (i.hasNext()) {
                val call = i.next()
                if (!participants.contains(call.id)) {
                    Log.d(TAG, "conference changed: removing participant " + call.id + " " + call.contact)
                    call.confId = null
                    i.remove()
                    removed = true
                }
            }

            conf.hostCall?.let {
                it.setCallState(conf.hostConfState)
                callSubject.onNext(it)
            }

            conferenceSubject.onNext(conf)
            if (removed && conf.canDowngradeToCall) {
                // Remove the obsolete conference so later stale events can't recreate it.
                removeConference(confId)
                val call = conf.participants[0]
                call.confId = null
                addConference(call)
            }
        } catch (e: Exception) {
            Log.w(TAG, "exception in conferenceChanged", e)
        }
    }

    fun hangUpAny(accountId: String, callId: String) {
        calls.filterValues { it.id == callId }.forEach {
            val confId = it.value.confId
            if(confId != null)
                hangUpConference(accountId, confId)
            else
                hangUp(accountId, callId)
        }
    }

    companion object {
        @JvmStatic
        protected val TAG = CallService::class.simpleName!!
        const val MIME_TEXT_PLAIN = "text/plain"
        const val MIME_GEOLOCATION = "application/geo"
        const val MEDIA_TYPE_AUDIO = "MEDIA_TYPE_AUDIO"
        const val MEDIA_TYPE_VIDEO = "MEDIA_TYPE_VIDEO"

        val CALL_ALLOWED_VAL = SystemCall(true)
        val CALL_DISALLOWED_VAL = SystemCall(false)
        val CALL_ALLOWED = Single.just(CALL_ALLOWED_VAL)
        val CALL_DISALLOWED = Single.just(CALL_DISALLOWED_VAL)

        internal fun acceptedMedia(mediaList: List<Media>, hasVideo: Boolean, videoSource: String?): List<Media> =
            mediaList.map { media ->
                when {
                    media.mediaType != Media.MediaType.MEDIA_TYPE_VIDEO -> media
                    !hasVideo -> media.copy(isMuted = true)
                    videoSource != null && media.source.isNullOrEmpty() -> media.copy(source = videoSource)
                    else -> media
                }
            }
    }
}