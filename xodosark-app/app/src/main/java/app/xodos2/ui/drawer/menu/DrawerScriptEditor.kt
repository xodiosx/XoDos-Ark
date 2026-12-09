package app.xodos2.ui.drawer.menu

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import app.xodos2.ui.glass.GlassButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import app.xodos2.R
import kotlinx.coroutines.launch

@Composable
fun DrawerScriptEditor(
    title: String,
    initialText: String,
    onSave: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var text by remember { mutableStateOf(initialText) }
    LaunchedEffect(initialText) { text = initialText }

    val coroutineScope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = Color.White.copy(alpha = 0.92f),
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
    )

    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            // Auto-scroll to the end so newly typed lines stay visible
            coroutineScope.launch {
                scrollState.animateScrollTo(scrollState.maxValue)
            }
        },
        singleLine = false,
        maxLines = Int.MAX_VALUE,
        textStyle = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
        ),
        keyboardOptions = KeyboardOptions(
            autoCorrect = false,
            keyboardType = KeyboardType.Ascii,
            imeAction = ImeAction.None,
        ),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 120.dp, max = 320.dp)
            .padding(horizontal = 12.dp)
            .verticalScroll(scrollState),
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
    ) {
        GlassButton(onClick = { text = initialText }) {
            Text(stringResource(R.string.appscreen_reset), color = Color.White.copy(alpha = 0.8f))
        }
        GlassButton(onClick = { onSave(text.trimEnd()) }) {
            Text(stringResource(R.string.appscreen_save), color = Color(0xFFC3B6F9), fontWeight = FontWeight.Bold)
        }
    }
}