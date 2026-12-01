@file:Suppress("MatchingDeclarationName") // Named after what the file sets up, not after one of its declarations.

package io.cmpose.backendtemplate.sharing

import io.cmpose.backendtemplate.auth.requireUser
import io.cmpose.backendtemplate.plugins.ApiException
import io.cmpose.backendtemplate.plugins.SENSITIVE_LIMIT
import io.cmpose.backendtemplate.plugins.badRequest
import io.cmpose.backendtemplate.plugins.notFound
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.log
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import java.util.UUID

/** The body of an invite creation: the role the invited user gets (`editor` or `viewer`). */
@Serializable
data class InviteRequest(val role: Role)

/** The body of an invite preview or accept; the token travels in the body, never in the path or the query. */
@Serializable
data class InviteToken(val token: String)

private const val PERSONAL_NOT_SHARED = "A personal space cannot be shared"

private fun inviteUsed(): Nothing =
    throw ApiException(HttpStatusCode.Conflict, "INVITE_USED", "This invite has already been used")

// The joined space's id, or the error an accept that did not join answers with.
private fun joinedSpace(result: AcceptResult?): UUID = when (result) {
    null -> notFound()
    AcceptResult.Used -> inviteUsed()
    AcceptResult.Personal -> badRequest(PERSONAL_NOT_SHARED)
    AcceptResult.Revoked -> throw ApiException(HttpStatusCode.Gone, "INVITE_REVOKED", "This invite has been revoked")
    AcceptResult.Expired -> throw ApiException(HttpStatusCode.Gone, "INVITE_EXPIRED", "This invite has expired")
    is AcceptResult.Joined -> result.spaceId
}

/**
 * An OWNER creates single-use invite links, lists the pending ones (never their tokens) and revokes one; any signed-in
 * user previews and accepts one. An unknown or malformed token is a 404; a known one previews with its state, and
 * accepting it answers 409 `INVITE_USED` once used, 410 `INVITE_REVOKED` once revoked and 410 `INVITE_EXPIRED` once
 * expired. A personal space is not shared: inviting to one, or accepting an invite to one made earlier, is a 400.
 * Revoking a used invite is a 409 `INVITE_USED`; an invite id of another space, or no UUID, is a 404. Every
 * invite route but the list counts against [SENSITIVE_LIMIT]: tokens cannot be guessed at speed, nor invites minted
 * or revoked in bulk. The list is a read, like the members list, so only the global limit counts it: the owner's
 * members screen loads it each time without spending the sensitive budget.
 */
fun Route.inviteRoutes(spaces: SpaceRepository, invites: InviteRepository) {
    get("/api/v1/spaces/{id}/invites") {
        val membership = call.requireRole(spaces, call.parameters["id"].orEmpty(), Role.OWNER)
        call.respond(invites.pending(membership.spaceId))
    }
    rateLimit(SENSITIVE_LIMIT) {
        post("/api/v1/spaces/{id}/invites") {
            val membership = call.requireRole(spaces, call.parameters["id"].orEmpty(), Role.OWNER)
            val role = call.receive<InviteRequest>().role
            if (role == Role.OWNER) badRequest("The owner role cannot be granted")
            if (spaces.isPersonal(membership.spaceId)) badRequest(PERSONAL_NOT_SHARED)
            call.respond(HttpStatusCode.Created, invites.create(membership.spaceId, membership.userId, role))
        }
        delete("/api/v1/spaces/{id}/invites/{inviteId}") {
            val membership = call.requireRole(spaces, call.parameters["id"].orEmpty(), Role.OWNER)
            val inviteId = uuidOrNull(call.parameters["inviteId"].orEmpty()) ?: notFound()
            when (invites.revoke(membership.spaceId, inviteId)) {
                RevokeResult.REVOKED -> {
                    call.application.log.info("Invite revoked")
                    call.respond(HttpStatusCode.NoContent)
                }
                // Nothing changed, so no audit line; the client gets the same answer as for a revoke.
                RevokeResult.UNCHANGED -> call.respond(HttpStatusCode.NoContent)
                RevokeResult.USED -> inviteUsed()
                RevokeResult.NOT_FOUND -> notFound()
            }
        }
        post("/api/v1/invites/preview") {
            call.requireUser()
            call.respond(invites.preview(call.receive<InviteToken>().token) ?: notFound())
        }
        post("/api/v1/invites/accept") {
            val user = call.requireUser()
            val spaceId = joinedSpace(invites.accept(call.receive<InviteToken>().token, user, spaces))
            call.respond(spaces.get(spaceId, user) ?: notFound())
        }
    }
}
