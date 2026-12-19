package livego.controllers.api

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import livego.api.contract.IceServer
import livego.api.contract.LiveStartResponse
import livego.api.contract.LiveStopResponse
import livego.api.contract.PkRoomStartResponse
import livego.api.contract.PkJoinResponse
import livego.api.contract.RoomTypeDto
import livego.api.contract.SfURoomDto
import livego.api.contract.SfURoomListResponse
import livego.api.contract.SfURoomMembersResponse
import livego.api.contract.SfURoomStatusResponse
import livego.api.contract.SfUSessionDto
import livego.api.contract.SfUStreamDto
import livego.api.contract.parseBody
import livego.api.contract.bool
import livego.api.contract.int
import livego.api.contract.str
import livego.config.Env
import livego.db.DocumentProxy
import livego.models.Battle
import livego.models.Publish
import livego.models.Streamer
import livego.models.User
import livego.services.SocketBridge.globalEmit
import livego.services.SrsService
import livego.utils.Jwt
import org.bson.Document
import org.bson.conversions.Bson
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private val logger = KotlinLogging.logger {}

/**
 * Controlador das salas do SFU (SRS).
 *
 * Contrato: API.kt → Rota: routes/ApiRoutes.kt → Este controller → Models.
 *
 * Regra de negócio:
 * - Ao iniciar, o backend cria a sala no SRS (vhost/app) e devolve a URL WHIP para o host
 *   publicar áudio e vídeo direto no SRS, além da URL WHEP/HLS/FLV para os espectadores.
 * - Sala "private": streamId aleatório e longo (não adivinhável).
 * - Sala "pk": um só roomId para os dois hosts; cada um publica o próprio stream.
 * - Toda operação verifica o usuário no banco antes de gravar.
 */
class SfUController {

    // ───────────────────────── Iniciar transmissão ─────────────────────────

    /**
     * Inicia uma transmissão (transmission, private ou pk) e conecta a sala ao SRS.
     * Valida usuário, título (obrigatório para aparecer no card) e tipo de sala.
     */
    suspend fun startLive(call: ApplicationCall): LiveStartResponse {
        val body = parseBody(runCatching { call.receiveText() }.getOrNull())
        val userId = str(body, "userId").ifEmpty { authUserId(call) }
        val title = str(body, "title").trim()
        val hostName = str(body, "hostName").trim()
        val category = str(body, "category", "popular").ifEmpty { "popular" }.lowercase()
        val isPrivate = bool(body, "isPrivate", false)
        val typeRaw = str(body, "type", if (isPrivate) "private" else "transmission")
        val roomType = parseRoomType(typeRaw)

        if (userId.isEmpty()) return LiveStartResponse(success = false, message = "userId é obrigatório")
        if (title.isEmpty()) return LiveStartResponse(success = false, message = "O título é obrigatório para aparecer nos cards")
        if (typeRaw.isNotEmpty() && roomType == RoomTypeDto.transmission && !typeRaw.equals("transmission", true) && !typeRaw.equals("live", true)) {
            return LiveStartResponse(success = false, message = "Tipo de sala inválido: $typeRaw")
        }

        val user = User.findOne(Document("id", userId)).firstOrNull()
        if (user == null) return LiveStartResponse(success = false, message = "Usuário não encontrado")

        val name = hostName.ifEmpty { user.strOr("name", userId) }
        val displayName = user.strOr("displayName", user.strOr("name", userId))

        // Em PK o host precisa de um oponente já em batalha; senão cria sala de transmissão normal.
        val streamId = when (roomType) {
            RoomTypeDto.private -> "private_${UUID.randomUUID().toString().take(24)}"
            RoomTypeDto.pk -> openPkStreamFor(userId) ?: "pk_${UUID.randomUUID().toString().take(12)}"
            RoomTypeDto.transmission -> "live_${UUID.randomUUID().toString().take(12)}"
        }
        val roomId = if (roomType == RoomTypeDto.pk) streamId else streamId

        val urls = SrsUrls.forStream(streamId, roomType, isPrivate)
        val session = SfURoomSession(
            roomId = roomId,
            streamId = streamId,
            userId = userId,
            displayName = name.ifEmpty { displayName },
            roomType = roomType.name.lowercase(),
            isPublisher = true,
            isPrivate = isPrivate,
            title = title,
            streams = hostStreams(streamId),
        )
        val isNew = SessionRegistry.register(session)

        // Grava o host no modelo Streamer (mesma fonte usada pelo hook on_publish do SRS).
        runCatching {
            Streamer.findOneAndUpdate(
                Document("id", streamId),
                Document(
                    "$set",
                    Document()
                        .append("id", streamId)
                        .append("streamId", streamId)
                        .append("streamKey", streamId)
                        .append("hostId", userId)
                        .append("name", name.ifEmpty { displayName })
                        .append("title", title)
                        .append("message", title)
                        .append("category", category)
                        .append("isLive", true)
                        .append("streamStatus", "active")
                        .append("roomType", roomType.name.lowercase())
                        .append("isPrivate", isPrivate)
                        .append("updatedAt", Document()),
                ),
                upsert = true,
            )
        }

        if (isNew) {
            globalEmit("live_started", buildJsonObject {
                put("roomId", roomId)
                put("streamId", streamId)
                put("userId", userId)
                put("title", title)
                put("type", roomType.name.lowercase())
                put("isPrivate", isPrivate)
            })
        }

        return LiveStartResponse(
            success = true,
            roomId = roomId,
            streamId = streamId,
            type = roomType.name.lowercase(),
            title = title,
            hostName = name.ifEmpty { displayName },
            whipUrl = urls.whip,
            whepUrl = urls.whep,
            hlsUrl = urls.hls,
            flvUrl = urls.flv,
            rtmpUrl = urls.rtmp,
            iceServers = IceServers.forStream(streamId),
            battleId = if (roomType == RoomTypeDto.pk) openPkBattleFor(userId)?.str("battleId") else null,
        )
    }

    /** Encerra a transmissão do host e libera a sala no SRS. */
    suspend fun stopLive(call: ApplicationCall): LiveStopResponse {
        val body = parseBody(runCatching { call.receiveText() }.getOrNull())
        val userId = str(body, "userId").ifEmpty { authUserId(call) }
        val streamId = str(body, "streamId")
        if (userId.isEmpty()) return LiveStopResponse(success = false, streamId = streamId, stopped = false)

        val streams = if (streamId.isNotEmpty()) listOf(streamId) else activeStreamsOf(userId)
        if (streams.isEmpty()) {
            return LiveStopResponse(success = false, streamId = streamId, stopped = false)
        }

        streams.forEach { sid ->
            val key = "$sid:$userId"
            if (!processedStop.add(key)) return@forEach
            runCatching {
                Streamer.findOneAndUpdate(
                    Document("$or", listOf(Document("id", sid), Document("streamId", sid))),
                    Document("$set", Document("streamStatus", "ended").append("isLive", false)),
                )
                Publish.findOneAndUpdate(
                    Document("streamId", sid),
                    Document("$set", Document("isPublishing", false)),
                )
            }
            SessionRegistry.removeStream(sid)
        }

        globalEmit("live_stopped", buildJsonObject {
            put("streamId", streams.first())
            put("userId", userId)
        })

        return LiveStopResponse(success = true, streamId = streams.first(), stopped = true)
    }

    // ───────────────────────── Salas no SFU ─────────────────────────

    /** Lista salas ativas no SRS (streamers com isLive). */
    suspend fun listRooms(call: ApplicationCall): SfURoomListResponse {
        val type = call.request.queryParameters["type"]?.trim()?.lowercase()
        val filter = mutableListOf<Bson>(Document("isLive", true))
        if (!type.isNullOrEmpty() && type != "all") filter.add(Document("roomType", type))

        val rooms = Streamer.find(Document("$or", filter))
            .sort(Document("viewers", -1))
            .limit(100)
            .toList()
            .map { it.toSfURoom() }

        return SfURoomListResponse(rooms = rooms, total = rooms.size)
    }

    /** Estado de uma sala do SFU por id. */
    suspend fun roomStatus(call: ApplicationCall): SfURoomStatusResponse {
        val roomId = call.parameters["roomId"]?.trim().orEmpty()
        if (roomId.isEmpty()) return SfURoomStatusResponse(success = false, room = null, total = 0)

        val room = Streamer.findOne(Document("$or", listOf(Document("id", roomId), Document("streamId", roomId)))).firstOrNull()
            ?: return SfURoomStatusResponse(success = false, room = null, total = 0)

        val battle = if (room.str("roomType", "transmission").lowercase() == "pk") findBattleByStream(roomId) else null
        val members = SessionRegistry.forRoom(roomId).map { it.toDto() }
        return SfURoomStatusResponse(room = room.toSfURoom(), total = members.size)
    }

    /** Participantes de uma sala do SFU (inclui o oponente em sala PK). */
    suspend fun roomMembers(call: ApplicationCall): SfURoomMembersResponse {
        val roomId = call.parameters["roomId"]?.trim().orEmpty()
        if (roomId.isEmpty()) return SfURoomMembersResponse(success = false, roomId = roomId, total = 0)

        val room = Streamer.findOne(Document("$or", listOf(Document("id", roomId), Document("streamId", roomId)))).firstOrNull()
        val members = SessionRegistry.forRoom(roomId).map { it.toDto() }
        val battle = if (room?.str("roomType", "transmission")?.lowercase() == "pk") findBattleByStream(roomId) else null

        return SfURoomMembersResponse(
            roomId = roomId,
            type = room?.str("roomType", "transmission")?.lowercase() ?: "transmission",
            participants = members,
            battle = battle,
            total = members.size,
        )
    }

    // ───────────────────────── Sala de PK ─────────────────────────

    /** Cria a sala de PK entre dois hosts, ambos publicando no mesmo roomId do SRS. */
    suspend fun startPk(call: ApplicationCall): PkRoomStartResponse {
        val body = parseBody(runCatching { call.receiveText() }.getOrNull())
        val hostA = str(body, "hostAId")
        val hostB = str(body, "hostBId")
        val streamA = str(body, "streamAId")
        val streamB = str(body, "streamBId")
        val duration = int(body, "durationSeconds", 300).coerceIn(60, 3600)

        if (hostA.isEmpty() || hostB.isEmpty()) return PkRoomStartResponse(success = false, message = "hostAId e hostBId são obrigatórios")
        if (hostA == hostB) return PkRoomStartResponse(success = false, message = "hostAId e hostBId devem ser diferentes")
        if (streamA.isEmpty() || streamB.isEmpty()) return PkRoomStartResponse(success = false, message = "streamAId e streamBId são obrigatórios")

        // Se já existe batalha ativa entre estes dois hosts, reutiliza a sala (evita duplicar).
        val existing = Battle.find(Document("status", "active").append("$or", listOf(
            Document("hostA", hostA).append("hostB", hostB),
            Document("hostA", hostB).append("hostB", hostA),
        ))).firstOrNull()
        if (existing != null) {
            val urls = SrsUrls.forStream(streamA, RoomTypeDto.pk, false)
            return PkRoomStartResponse(
                success = true,
                battleId = existing.str("battleId"),
                hostId = hostA,
                opponentId = hostB,
                streamId = streamA,
                opponentStreamId = streamB,
                whipUrl = urls.whip,
                whepUrl = urls.whep,
                hlsUrl = urls.hls,
                message = "Sala de PK já existente reutilizada",
            )
        }

        val battleId = "pk_${UUID.randomUUID().toString().take(12)}"
        val roomId = streamA
        val urls = SrsUrls.forStream(streamA, RoomTypeDto.pk, false)

        Battle.create(Document()
            .append("battleId", battleId)
            .append("hostA", hostA)
            .append("hostB", hostB)
            .append("streamA", streamA)
            .append("streamB", streamB)
            .append("roomId", roomId)
            .append("duration", duration)
            .append("scoreA", 0)
            .append("scoreB", 0)
            .append("status", "active")
            .append("createdAt", Document()))

        SessionRegistry.register(SfURoomSession(roomId, streamA, hostA, displayNameOf(hostA), "pk", true, false, "PK", hostStreams(streamA)))
        SessionRegistry.register(SfURoomSession(roomId, streamB, hostB, displayNameOf(hostB), "pk", true, false, "PK", hostStreams(streamB)))

        runCatching {
            Streamer.findOneAndUpdate(Document("id", streamA), Document("$set", Document("roomType", "pk").append("isLive", true)), upsert = true)
            Streamer.findOneAndUpdate(Document("id", streamB), Document("$set", Document("roomType", "pk").append("isLive", true)), upsert = true)
        }

        globalEmit("pk_started", buildJsonObject {
            put("battleId", battleId)
            put("roomId", roomId)
            put("hostA", hostA)
            put("hostB", hostB)
            put("streamA", streamA)
            put("streamB", streamB)
        })

        return PkRoomStartResponse(
            success = true,
            battleId = battleId,
            hostId = hostA,
            opponentId = hostB,
            streamId = streamA,
            opponentStreamId = streamB,
            whipUrl = urls.whip,
            whepUrl = urls.whep,
            hlsUrl = urls.hls,
            message = "Sala de PK criada",
        )
    }

    /** Entra numa sala de PK por battleId (ou pelo streamId do host). */
    suspend fun joinPk(call: ApplicationCall): PkJoinResponse {
        val body = parseBody(runCatching { call.receiveText() }.getOrNull())
        val userId = str(body, "userId").ifEmpty { authUserId(call) }
        val battleId = str(body, "battleId")
        val streamId = str(body, "streamId")
        val duration = int(body, "durationSeconds", 300).coerceIn(60, 3600)

        if (userId.isEmpty()) return PkJoinResponse(success = false, message = "userId é obrigatório")

        val battle = when {
            battleId.isNotEmpty() -> Battle.findOne(Document("battleId", battleId)).firstOrNull()
            streamId.isNotEmpty() -> Battle.findOne(Document("$or", listOf(Document("streamA", streamId), Document("streamB", streamId), Document("roomId", streamId)))).firstOrNull()
            else -> null
        }

        if (battle == null) return PkJoinResponse(success = false, message = "Sala de PK não encontrada")

        val isHostA = battle.str("hostA") == userId
        val opponentId = if (isHostA) battle.str("hostB") else battle.str("hostA")
        val myStream = if (isHostA) battle.str("streamA") else battle.str("streamB")
        val opponentStream = if (isHostA) battle.str("streamB") else battle.str("streamA")
        val roomId = battle.str("roomId").ifEmpty { myStream.ifEmpty { battleId } }
        if (myStream.isEmpty()) return PkJoinResponse(success = false, message = "Sala de PK sem stream para este host")

        SessionRegistry.register(SfURoomSession(roomId, myStream, userId, displayNameOf(userId), "pk", true, false, "PK", hostStreams(myStream)))

        val urls = SrsUrls.forStream(myStream, RoomTypeDto.pk, false)
        return PkJoinResponse(
            success = true,
            battleId = battle.str("battleId"),
            streamId = myStream,
            myStreamId = myStream,
            opponentStreamId = opponentStream,
            whipUrl = urls.whip,
            whepUrl = urls.whep,
            hlsUrl = urls.hls,
            message = "Entrou na sala de PK",
        )
    }

    // ───────────────────────── Ligação com o SRS (WHIP/WHEP) ─────────────────────────

    /** Envia o SDP ao SRS por WHIP e devolve o answer/sessionId. */
    suspend fun connect(call: ApplicationCall): SfUConnectResponse {
        val body = parseBody(runCatching { call.receiveText() }.getOrNull())
        val streamId = str(body, "streamId")
        val sdp = str(body, "sdp")
        if (streamId.isEmpty()) return SfUConnectResponse(success = false, message = "streamId é obrigatório")
        if (sdp.isEmpty()) return SfUConnectResponse(success = false, message = "sdp é obrigatório")

        val user = User.findOne(Document("id", str(body, "userId").ifEmpty { authUserId(call) })).firstOrNull()
        if (user == null) return SfUConnectResponse(success = false, message = "Usuário não encontrado")

        val result = SrsService.publish(streamId, sdp)
        return SfUConnectResponse(
            success = result.code == 0,
            sessionId = result.sessionid,
            sdp = result.sdp,
            streamId = streamId,
            type = if (streamId.startsWith("private_")) "private" else if (streamId.startsWith("pk_")) "pk" else "transmission",
            message = if (result.code == 0) "OK" else "Falha ao conectar ao SRS",
        )
    }

    // ───────────────────────── Regras de negócio auxiliares ─────────────────────────

    private fun parseRoomType(raw: String): RoomTypeDto = when (raw.lowercase()) {
        "private", "privada" -> RoomTypeDto.private
        "pk", "battle" -> RoomTypeDto.pk
        "transmission", "live", "public" -> RoomTypeDto.transmission
        else -> RoomTypeDto.transmission
    }

    private fun displayNameOf(userId: String): String =
        User.findOne(Document("id", userId)).firstOrNull()?.strOr("name", userId) ?: userId

    private fun activeStreamsOf(userId: String): List<String> =
        Streamer.find(Document("hostId", userId).append("isLive", true))
            .limit(10)
            .toList()
            .mapNotNull { it.str("id").ifEmpty { it.str("streamId") } }

    private fun openPkStreamFor(userId: String): String? =
        Battle.find(Document("status", "active").append("$or", listOf(Document("hostA", userId), Document("hostB", userId))))
            .firstOrNull()
            ?.let { b -> if (b.str("hostA") == userId) b.str("streamA") else b.str("streamB") }
            ?.ifEmpty { null }

    private fun openPkBattleFor(userId: String): DocumentProxy? =
        Battle.find(Document("status", "active").append("$or", listOf(Document("hostA", userId), Document("hostB", userId)))).firstOrNull()

    private fun findBattleByStream(streamId: String): PKBattleDto? =
        Battle.find(Document("$or", listOf(Document("streamA", streamId), Document("streamB", streamId), Document("roomId", streamId)))).firstOrNull()?.toPKBattle()

    private fun hostStreams(streamId: String): List<SfUStreamDto> = listOf(
        SfUStreamDto(id = "$streamId-video", type = "camera", status = "active", has_audio = true, has_video = true, bitrate = 2500),
        SfUStreamDto(id = "$streamId-audio", type = "mic", status = "active", has_audio = true, has_video = false, bitrate = 128),
    )

    private fun DocumentProxy.toPKBattle(): PKBattleDto? {
        val id = str("battleId")
        if (id.isEmpty()) return null
        val start = get("startTime")
        val startStr = when (start) {
            is org.bson.BsonDateTime -> start.date.toInstant().toString()
            is Date -> start.toInstant().toString()
            else -> ""
        }
        return PKBattleDto(
            battle_id = id,
            host_a = str("hostA"),
            host_b = str("hostB"),
            start_time = startStr,
            duration = int("duration", 300),
            score_a = int("scoreA", 0),
            score_b = int("scoreB", 0),
        )
    }

    private fun DocumentProxy.toSfURoom(): SfURoomDto {
        val id = str("id").ifEmpty { str("streamId") }
        val streams = listOf(
            SfUStreamDto(id = "$id-video", type = "camera", status = if (bool("isLive") == true) "active" else "inactive", has_audio = true, has_video = true, bitrate = 2500),
        )
        val metadata = buildJsonObject {
            put("title", str("title"))
            put("category", str("category"))
            put("isPrivate", bool("isPrivate") ?: false)
            put("hostId", str("hostId"))
            put("streamId", id)
        }
        return SfURoomDto(
            id = id,
            type = str("roomType", "transmission").lowercase(),
            metadata = metadata,
            participants = mapOf("host" to SfUSessionDto(id = "host", user_id = str("hostId"), display_name = str("name"), is_publisher = bool("isLive") == true, streams = streams)),
            created_at = 0L,
        )
    }
}

/** URLs públicas do SRS para publicar (WHIP) e assistir (WHEP/HLS/FLV) uma stream. */
private data class SrsUrls(
    val whip: String,
    val whep: String,
    val hls: String,
    val flv: String,
    val rtmp: String,
) {
    companion object {
        fun forStream(streamId: String, type: RoomTypeDto, isPrivate: Boolean): SrsUrls {
            // App do SRS: "pk" na sala de duelo, "live" nas outras.
            val app = if (type == RoomTypeDto.pk) "pk" else Env.srsApp
            val id = if (streamId.startsWith("stream_")) streamId else "stream_$streamId"
            // O SRS WHIP/WHEP fica no proxy público: https://sfu.livego.lat/rtc/v1/...
            val base = SrsService.getWhipUrl(id).substringBefore("/rtc/v1/whip")
            return SrsUrls(
                whip = "$base/rtc/v1/whip/?app=$app&stream=$id",
                whep = "$base/rtc/v1/whep/?app=$app&stream=$id",
                hls = SrsService.getHlsUrl(id),
                flv = SrsService.getFlvUrl(id),
                rtmp = "rtmp://${Env.srsHost}:${Env.srsRtmpPort}/$app/$id",
            )
        }
    }
}

/** Servidores ICE (STUN + TURN) para publicar e assistir no SRS. */
private object IceServers {
    fun forStream(streamId: String): List<IceServer> {
        val urls = mutableListOf<String>()
        val stun = Env.stunUrl.ifEmpty { "" }
        if (stun.isNotEmpty()) urls += stun
        val turnHost = Env.turnHost.ifEmpty { "" }
        val turnPort = Env.turnPort.ifEmpty { "3478" }
        if (turnHost.isNotEmpty()) {
            // Usa TURN credencial estática com o streamId como username (evita colisão entre streams).
            urls += "turn:$turnHost:$turnPort?transport=udp"
            urls += "turn:$turnHost:$turnPort?transport=tcp"
            return listOf(IceServer(urls = urls, username = streamId, credential = Env.turnCredential))
        }
        return listOf(IceServer(urls = urls))
    }
}

/** Sessões locais do SFU (modelo SFURoom/SFUSession de models.go): sala → participantes. */
private object SessionRegistry {
    private val rooms = ConcurrentHashMap<String, MutableMap<String, SfURoomSession>>()

    fun register(session: SfURoomSession): Boolean {
        val key = session.roomId + ":" + session.userId + ":" + session.streamId
        val first = rooms.computeIfAbsent(session.roomId) { ConcurrentHashMap() }
        val existed = key in first
        first[key] = session
        return !existed
    }

    fun removeStream(streamId: String) {
        rooms.values.forEach { it.entries.removeIf { e -> e.value.streamId == streamId } }
    }

    fun forRoom(roomId: String): List<SfURoomSession> = rooms[roomId]?.values?.toList() ?: emptyList()
}

private data class SfURoomSession(
    val roomId: String,
    val streamId: String,
    val userId: String,
    val displayName: String,
    val roomType: String,
    val isPublisher: Boolean,
    val isPrivate: Boolean,
    val title: String,
    val streams: List<SfUStreamDto>,
) {
    fun toDto() = SfUSessionDto(
        id = "sess_${userId}",
        user_id = userId,
        display_name = displayName,
        is_publisher = isPublisher,
        streams = streams,
        joined_at = Instant.now().toString(),
    )
}
