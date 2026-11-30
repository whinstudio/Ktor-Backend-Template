@file:Suppress("MatchingDeclarationName") // Named after what the file sets up, not after one of its declarations.

package io.cmpose.backendtemplate.sharing

import io.cmpose.backendtemplate.config.MemberEmailVisibility
import io.cmpose.backendtemplate.plugins.ApiException
import io.cmpose.backendtemplate.plugins.badRequest
import io.cmpose.backendtemplate.plugins.notFound
import io.cmpose.backendtemplate.users.UserId
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable

/** The body of a role change. */
@Serializable
data class RoleChange(val role: Role)

/** The `{userId}` path parameter; anything but a UUID names no member (404). */
private fun ApplicationCall.targetUser(): UserId = UserId(uuidOrNull(parameters["userId"].orEmpty()) ?: notFound())

/** Answers a refused or applied [MemberChange]; the last OWNER is a 409 `LAST_OWNER`. */
private suspend fun ApplicationCall.respondChange(change: MemberChange) = when (change) {
    MemberChange.DONE -> respond(HttpStatusCode.NoContent)
    MemberChange.NOT_MEMBER -> notFound()
    MemberChange.LAST_OWNER ->
        throw ApiException(HttpStatusCode.Conflict, "LAST_OWNER", "A space needs at least one owner")
}

/**
 * The members list as [viewer] may see it: with [MemberEmailVisibility.OWNERS] only an OWNER sees the other members'
 * emails, everyone else gets null in their place; each member always sees their own.
 */
internal fun List<MemberResponse>.withEmailsFor(
    viewer: Membership,
    visibility: MemberEmailVisibility,
): List<MemberResponse> {
    if (visibility == MemberEmailVisibility.MEMBERS || viewer.role == Role.OWNER) return this
    val own = viewer.userId.toString()
    return map { if (it.userId == own) it else it.copy(email = null) }
}

/**
 * Members of a space: any member lists them and may leave; an OWNER changes roles and removes members. The OWNER role
 * is never granted, and the last OWNER can neither leave, be removed nor lose the role (409 `LAST_OWNER`). Anyone
 * whose role is too low gets 404, the same as a non-member. Who sees the other members' emails follows
 * [emailsVisibleTo] (`MEMBER_EMAILS_VISIBLE_TO`).
 */
fun Route.memberRoutes(spaces: SpaceRepository, emailsVisibleTo: MemberEmailVisibility) {
    get("/api/v1/spaces/{id}/members") {
        val membership = call.requireRole(spaces, call.parameters["id"].orEmpty(), Role.VIEWER)
        call.respond(spaces.members(membership.spaceId).withEmailsFor(membership, emailsVisibleTo))
    }
    patch("/api/v1/spaces/{id}/members/{userId}") {
        val membership = call.requireRole(spaces, call.parameters["id"].orEmpty(), Role.OWNER)
        val target = call.targetUser()
        val role = call.receive<RoleChange>().role
        if (role == Role.OWNER) badRequest("The owner role cannot be granted")
        call.respondChange(spaces.setRole(membership.spaceId, target, role))
    }
    delete("/api/v1/spaces/{id}/members/{userId}") {
        val membership = call.requireRole(spaces, call.parameters["id"].orEmpty(), Role.OWNER)
        call.respondChange(spaces.removeMember(membership.spaceId, call.targetUser()))
    }
    post("/api/v1/spaces/{id}/leave") {
        val membership = call.requireRole(spaces, call.parameters["id"].orEmpty(), Role.VIEWER)
        call.respondChange(spaces.removeMember(membership.spaceId, membership.userId))
    }
}
