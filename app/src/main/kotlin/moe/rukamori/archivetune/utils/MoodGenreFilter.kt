package moe.rukamori.archivetune.utils

import moe.rukamori.archivetune.innertube.pages.MoodAndGenres

/**
 * Moods & genres without the ones that won't apply here (family, J-pop, K-pop, regional and religious
 * categories and so on). Moods like Chill, Party or Workout and the main genres stay.
 */
private val UnwantedMoodsAndGenres =
    Regex(
        "family|kids|child|j-?pop|k-?pop|c-?pop|mandopop|cantopop|anime|bollywood|indian|desi|tamil|telugu|" +
            "kannada|malayalam|marathi|bengali|bhojpuri|carnatic|hindustani|ghazal|devotional|christian|gospel|" +
            "worship|religious|spiritual|arabic|turkish|persian|korean|japanese|chinese|thai|vietnamese|" +
            "indonesian|filipino|opm|brazilian|sertanejo|forr[oó]|portuguese|german|schlager|french|italian|" +
            "spanish|mexican|regional|cumbia|banda|country|americana|folk|bluegrass|classical|opera|" +
            "metal|jazz|blues|holiday|christmas|halloween|decades|1950s|1960s|1970s|'?50s|'?60s|'?70s|" +
            "children|nursery|lullab|polka|world|black lives",
        RegexOption.IGNORE_CASE,
    )

fun List<MoodAndGenres.Item>.withoutUnwanted(): List<MoodAndGenres.Item> =
    filterNot { UnwantedMoodsAndGenres.containsMatchIn(it.title) }
