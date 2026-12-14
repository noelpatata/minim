package com.noel.minim

/** What YouTube Music pages are made of, the same shapes as the PC version's api.rs. */
enum class Kind { Song, Album, Artist, Playlist }

data class Item(
    var kind: Kind = Kind.Song,
    var id: String = "",
    var title: String = "",
    var artists: String = "",
    var artistId: String? = null,
    var album: String = "",
    var albumId: String? = null,
    var sub: String = "",
    var secs: Int? = null,
    var thumb: String? = null,
    var ok: Boolean = true,
    var like: Boolean? = null,
)

enum class Style { Carousel, List, Grid, Top }

sealed class Cont {
    data class Token(val t: String) : Cont()
    data class CToken(val t: String) : Cont()
}

data class Section(
    val title: String,
    val items: MutableList<Item>,
    val style: Style,
    var more: String? = null,
    var cont: Cont? = null,
)

data class Header(
    var title: String = "",
    var sub: String = "",
    var kindLine: String = "",
    var thumb: String? = null,
    var radio: String? = null,
    var author: String = "",
    var authorId: String? = null,
)

class Page(
    var header: Header? = null,
    val sections: MutableList<Section> = mutableListOf(),
    var moreSections: Cont? = null,
) {
    fun songs(): List<Item> = sections.filter { it.style == Style.List }.flatMap { it.items }.filter { it.kind == Kind.Song && it.ok }
}
