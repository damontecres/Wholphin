package com.github.damontecres.wholphin.services.streamahead

/**
 * Region used for every streaming availability and certification query
 */
const val DISCOVER_REGION = "GB"

/**
 * A streaming service, such as Netflix, and the watch provider IDs that belong to it
 *
 * One service can have several IDs, for example a plan with adverts
 */
data class StreamingService(
    val slug: String,
    val name: String,
    val providerIds: List<Int>,
)

private data class ServiceDefinition(
    val slug: String,
    val name: String,
    val aliases: Set<String>,
)

// Aliases are compared after normalizing, see [normalize]
private val definitions =
    listOf(
        ServiceDefinition("netflix", "Netflix", setOf("netflix", "netflixstandardwithads", "netflixbasicwithads")),
        ServiceDefinition("prime-video", "Prime Video", setOf("amazonprimevideo", "primevideo", "amazonprimevideowithads")),
        ServiceDefinition("disney-plus", "Disney+", setOf("disneyplus")),
        ServiceDefinition("apple-tv-plus", "Apple TV+", setOf("appletvplus", "appletv")),
        ServiceDefinition("now-sky", "NOW / Sky", setOf("nowtv", "now", "skygo")),
        ServiceDefinition("paramount-plus", "Paramount+", setOf("paramountplus", "paramountpluswithads", "paramountplusbasicwithads")),
        ServiceDefinition("bbc-iplayer", "BBC iPlayer", setOf("bbciplayer")),
        ServiceDefinition("itvx", "ITVX", setOf("itvx", "itvxpremium")),
        ServiceDefinition("channel-4", "Channel 4", setOf("channel4", "all4")),
    )

private fun normalize(name: String): String =
    name
        .lowercase()
        .replace("+", "plus")
        .filter { it.isLetterOrDigit() }

/**
 * Pick the main UK services from the full list of watch providers
 *
 * Matches exact names so that resold channels, such as "Paramount+ Amazon Channel", are left out.
 * Services the server does not know about are omitted.
 *
 * @param providers pairs of provider ID and name for [DISCOVER_REGION]
 */
fun findUkServices(providers: List<Pair<Int, String>>): List<StreamingService> {
    val byName = providers.groupBy({ normalize(it.second) }, { it.first })
    return definitions.mapNotNull { service ->
        val ids = service.aliases.flatMap { byName[it].orEmpty() }.distinct()
        if (ids.isEmpty()) {
            null
        } else {
            StreamingService(service.slug, service.name, ids)
        }
    }
}
