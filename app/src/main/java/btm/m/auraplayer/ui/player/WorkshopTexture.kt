// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import btm.m.auraplayer.data.WorkshopPack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val LocalWorkshopPack = staticCompositionLocalOf<WorkshopPack?> { null }

@Composable
internal fun WorkshopTexture(
    name: String,
    modifier: Modifier,
    pack: WorkshopPack? = LocalWorkshopPack.current,
    description: String? = null,
): Boolean {
    val path = "textures/$name.png"
    if (pack == null || !pack.has(path)) return false
    val bitmap by key(pack, path) {
        produceState<ImageBitmap?>(null) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = pack.read(path) ?: return@runCatching null
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }.getOrNull()
            }
        }
    }
    val ready = bitmap ?: return false
    Image(ready, description, modifier, contentScale = ContentScale.Crop)
    return true
}
