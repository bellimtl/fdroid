package fr.fabien.piaille

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class Palette(val fond: Color, val carte: Color, val bulle: Color, val texte: Color, val gris: Color, val trait: Color, val accent: Color, val vert: Color)

private val CLAIR = Palette(Color(0xFFFBF5F1), Color.White, Color.White, Color(0xFF2A1A22), Color(0xFF7D6A73), Color(0xFFEFE3DD), Color(0xFFCF3F4E), Color(0xFF1E8E5A))
private val SOMBRE = Palette(Color(0xFF150F16), Color(0xFF211923), Color(0xFF2B212D), Color(0xFFF6ECEF), Color(0xFFA7969F), Color(0xFF33283A), Color(0xFFFF8163), Color(0xFF57D69A))
val LocalPalette = staticCompositionLocalOf { CLAIR }
val P: Palette @Composable get() = LocalPalette.current
val DEGRADE = Brush.linearGradient(listOf(Color(0xFFE2562F), Color(0xFFC2255C)))

@Composable
fun Theme(sombre: Boolean = isSystemInDarkTheme(), contenu: @Composable () -> Unit) {
    val p = if (sombre) SOMBRE else CLAIR
    val s = (if (sombre) darkColorScheme() else lightColorScheme()).copy(primary = p.accent, background = p.fond, surface = p.carte, onSurface = p.texte, onBackground = p.texte,
        surfaceContainerHigh = p.carte, surfaceContainer = p.carte, surfaceContainerLow = p.carte, onSurfaceVariant = p.gris, outline = p.gris, surfaceContainerHighest = p.trait, onPrimary = p.carte, secondaryContainer = p.trait, onSecondaryContainer = p.texte)
    CompositionLocalProvider(LocalPalette provides p) { MaterialTheme(colorScheme = s) { Surface(color = p.fond, contentColor = p.texte, content = contenu) } }
}

@Composable
fun T(t: String, taille: Int = 16, gras: Boolean = false, couleur: Color = Color.Unspecified, modifier: Modifier = Modifier, lignes: Int = Int.MAX_VALUE) =
    Text(t, modifier, couleur, taille.sp, fontWeight = if (gras) FontWeight.SemiBold else null, lineHeight = (taille * 1.35).sp, maxLines = lignes, overflow = TextOverflow.Ellipsis)

private val TEINTES = listOf(0xFFE2562F to 0xFFC2255C, 0xFF7048E8 to 0xFFC2255C, 0xFF1C7ED6 to 0xFF5F3DC4, 0xFF0C8599 to 0xFF1C7ED6, 0xFF2B8A3E to 0xFF0C8599, 0xFFB8680B to 0xFFD9480F, 0xFF9C36B5 to 0xFF5F3DC4, 0xFFC2255C to 0xFF862E9C)

@Composable
fun Avatar(nom: String, boite: String, taille: Dp, enLigne: Boolean = false) = Box {
    val t = TEINTES[(boite.take(4).toIntOrNull(16) ?: 0) % TEINTES.size]
    Box(Modifier.size(taille).clip(CircleShape).background(Brush.linearGradient(listOf(Color(t.first), Color(t.second)))), Alignment.Center) {
        Text(nom.trim().split(" ").filter { it.isNotEmpty() }.take(2).joinToString("") { it.substring(0, it.offsetByCodePoints(0, 1)).uppercase() }, color = Color.White, fontSize = (taille.value * .38f).sp, fontWeight = FontWeight.SemiBold)
    }
    if (enLigne) Box(Modifier.align(Alignment.BottomEnd).size(taille * .3f).clip(CircleShape).background(P.fond).padding(2.dp).clip(CircleShape).background(P.vert))
}

@Composable
fun Bouton(t: String, icone: ImageVector? = null, plein: Boolean = true, actif: Boolean = true, modifier: Modifier = Modifier, clic: () -> Unit) =
    Row(modifier.heightIn(min = 52.dp).clip(RoundedCornerShape(26.dp)).then(if (plein && actif) Modifier.background(DEGRADE) else Modifier.background(P.trait))
        .clickable(enabled = actif, onClick = clic).padding(horizontal = 22.dp, vertical = 12.dp), Arrangement.Center, Alignment.CenterVertically) {
        val c = if (plein && actif) Color.White else if (actif) P.texte else P.gris
        if (icone != null) { Icon(icone, null, tint = c); Spacer(Modifier.width(10.dp)) }
        T(t, 16, true, c)
    }

@Composable
fun Entete(titre: String, retour: () -> Unit) = Row(Modifier.fillMaxWidth().padding(4.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
    IconButton(retour) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Retour", tint = P.texte) }
    T(titre, 22, true, lignes = 1)
}

@Composable
fun Carte(modifier: Modifier = Modifier, contenu: @Composable ColumnScope.() -> Unit) =
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(P.carte), content = contenu)

@Composable
fun Ligne(icone: ImageVector, titre: String, detail: String = "", couleur: Color = P.texte, droite: @Composable () -> Unit = {}, clic: (() -> Unit)? = null) =
    Row(Modifier.fillMaxWidth().then(if (clic != null) Modifier.clickable(onClick = clic) else Modifier).padding(18.dp, 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icone, null, tint = if (couleur == P.texte) P.gris else couleur); Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) { T(titre, 16, couleur = couleur); if (detail.isNotEmpty()) T(detail, 13, couleur = P.gris) }
        Spacer(Modifier.width(10.dp)); droite()
    }
