package com.github.damontecres.wholphin.data.model

import com.github.damontecres.wholphin.data.filter.DiscoverFilter
import com.github.damontecres.wholphin.data.filter.DiscoverSortAndDirection
import kotlinx.serialization.Serializable

@Serializable
data class DiscoverDisplayInfo(
    val sort: DiscoverSortAndDirection,
    val filter: DiscoverFilter,
)
