package app.strata.browser.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.graphics.vector.ImageVector

/** Symbol catalog for Space and folder icons (stored as "sym:<name>"). */
object Symbols {
    val all: List<Pair<String, ImageVector>> = listOf(
        "home" to Icons.Rounded.Home, "work" to Icons.Rounded.Work, "school" to Icons.Rounded.School,
        "star" to Icons.Rounded.Star, "favorite" to Icons.Rounded.Favorite, "bolt" to Icons.Rounded.Bolt,
        "code" to Icons.Rounded.Code, "terminal" to Icons.Rounded.Terminal, "science" to Icons.Rounded.Science,
        "book" to Icons.Rounded.MenuBook, "news" to Icons.Rounded.Newspaper, "music" to Icons.Rounded.MusicNote,
        "movie" to Icons.Rounded.Movie, "game" to Icons.Rounded.SportsEsports, "palette" to Icons.Rounded.Palette,
        "camera" to Icons.Rounded.PhotoCamera, "travel" to Icons.Rounded.Flight, "map" to Icons.Rounded.Map,
        "shopping" to Icons.Rounded.ShoppingBag, "money" to Icons.Rounded.Payments, "chart" to Icons.Rounded.BarChart,
        "chat" to Icons.Rounded.Forum, "mail" to Icons.Rounded.Mail, "calendar" to Icons.Rounded.CalendarMonth,
        "fitness" to Icons.Rounded.FitnessCenter, "food" to Icons.Rounded.Restaurant, "coffee" to Icons.Rounded.LocalCafe,
        "pets" to Icons.Rounded.Pets, "eco" to Icons.Rounded.Eco, "sun" to Icons.Rounded.WbSunny,
        "moon" to Icons.Rounded.DarkMode, "cloud" to Icons.Rounded.Cloud, "rocket" to Icons.Rounded.RocketLaunch,
        "lab" to Icons.Rounded.Biotech, "build" to Icons.Rounded.Build, "lock" to Icons.Rounded.Lock,
        "key" to Icons.Rounded.Key, "shield" to Icons.Rounded.Shield, "folder" to Icons.Rounded.Folder,
        "bookmark" to Icons.Rounded.Bookmark, "lightbulb" to Icons.Rounded.Lightbulb, "brush" to Icons.Rounded.Brush,
        "sports" to Icons.Rounded.SportsSoccer, "public" to Icons.Rounded.Public, "groups" to Icons.Rounded.Groups,
        "baby" to Icons.Rounded.ChildCare, "health" to Icons.Rounded.HealthAndSafety, "car" to Icons.Rounded.DirectionsCar,
    )
    private val byName = all.toMap()

    fun vector(icon: String): ImageVector? = if (icon.startsWith("sym:")) byName[icon.removePrefix("sym:")] else null
}
