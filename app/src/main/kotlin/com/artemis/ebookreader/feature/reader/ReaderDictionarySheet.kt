package com.artemis.ebookreader.feature.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.dictionary.DictionaryCredit
import com.artemis.ebookreader.data.dictionary.DictionaryQuery
import com.artemis.ebookreader.data.dictionary.DictionaryResult
import com.artemis.ebookreader.data.dictionary.OfflineDictionary
import com.artemis.ebookreader.data.dictionary.OnlineDictionary
import com.artemis.ebookreader.data.dictionary.dictionaryQuery
import com.artemis.ebookreader.data.dictionary.suppressDuplicateOnlineSenses
import com.artemis.ebookreader.data.dictionary.loadOnlineDefinition
import com.artemis.ebookreader.data.preferences.DictionarySettings
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.launch

private const val COLLAPSED_DEFINITION_COUNT = 3

private data class DefinitionGroup(val online: Boolean, val entryIndex: Int, val partOfSpeech: String?)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderDictionarySheet(
    selection: String,
    dictionary: OfflineDictionary,
    settings: DictionarySettings,
    fullscreen: Boolean,
    dark: Boolean,
    onlineLookup: suspend (DictionaryQuery) -> DictionaryResult = OnlineDictionary::lookup,
    networkAvailable: (() -> Boolean)? = null,
    onDismiss: () -> Unit,
) {
    val query = remember(selection) { dictionaryQuery(selection) }
    val automatic by settings.automatic.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var offline by remember(query) { mutableStateOf<DictionaryResult?>(null) }
    var online by remember(query) { mutableStateOf<DictionaryResult?>(null) }
    var onlineRequest by remember(query) { mutableIntStateOf(0) }
    var expandedGroups by remember(query) { mutableStateOf(emptySet<DefinitionGroup>()) }
    val offlineEntries = (offline as? DictionaryResult.Found)?.entries.orEmpty()
    val onlineEntries = (online as? DictionaryResult.Found)?.entries.orEmpty()
    val resolvedWord = offlineEntries.map { it.word }.distinct().singleOrNull()?.takeUnless { it == query?.key }
    val headerWord = resolvedWord ?: query?.selection ?: stringResource(R.string.dictionary_title)
    val headerPhonetics = (offlineEntries + onlineEntries)
        .firstOrNull { it.phonetics.isNotEmpty() }?.phonetics?.firstOrNull().orEmpty()
    val toggleGroup: (DefinitionGroup) -> Unit = { group ->
        expandedGroups = if (group in expandedGroups) expandedGroups - group else expandedGroups + group
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    val scope = rememberCoroutineScope()
    LaunchedEffect(query) {
        if (query != null) offline = dictionary.lookup(query)
    }
    LaunchedEffect(query, onlineRequest, automatic) {
        online = null
        if (query != null) {
            online = loadOnlineDefinition(query, automatic, onlineRequest > 0, connected = {
                networkAvailable?.invoke() ?: run {
                    val connectivity = context.getSystemService(ConnectivityManager::class.java)
                    val capabilities = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
                    capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                }
            }, provider = onlineLookup)
        }
    }

    ReaderModalSheet(
        sheetState = sheetState,
        fullscreen = fullscreen,
        dark = dark,
        onDismiss = onDismiss,
    ) { bodyModifier ->
        Column(bodyModifier) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = headerWord,
                        style = MaterialTheme.typography.headlineLarge,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (headerPhonetics.isNotEmpty()) {
                        Text(
                            text = headerPhonetics,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = {
                    scope.launch {
                        sheetState.hide()
                        if (!sheetState.isVisible) onDismiss()
                    }
                }) {
                    Icon(painterResource(R.drawable.ic_close_search), stringResource(R.string.close))
                }
            }
            Column(
                modifier = Modifier.fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 28.dp),
            ) {
                if (query == null) {
                    DictionaryNote(stringResource(R.string.dictionary_select_word))
                } else {
                    val headingWord = resolvedWord ?: query.key
                    dictionaryResults(
                        offline, headingWord, headerPhonetics, online = false,
                        expandedGroups = expandedGroups, toggleGroup = toggleGroup,
                    )
                    if (offlineEntries.isNotEmpty()) {
                        Text(
                            stringResource(R.string.dictionary_wordnet),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.Normal,
                            ),
                        )
                    }
                    Spacer(modifier = Modifier.height(20.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    Spacer(modifier = Modifier.height(20.dp))
                    if (automatic != true && onlineRequest == 0) {
                        Column {
                            TextButton(onClick = { onlineRequest++ }) {
                                Text(stringResource(R.string.dictionary_search_online))
                            }
                            if (automatic == false) {
                                DictionaryNote(stringResource(R.string.dictionary_online_disabled))
                            }
                            Text(
                                stringResource(R.string.dictionary_online_privacy),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = FontWeight.Normal,
                                ),
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_language),
                                contentDescription = stringResource(R.string.dictionary_online),
                                modifier = Modifier.width(16.dp).height(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = stringResource(R.string.dictionary_online_lookup),
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontWeight = FontWeight.Medium,
                                ),
                                modifier = Modifier.semantics { heading() },
                            )
                        }
                        Text(
                            stringResource(R.string.dictionary_online_privacy),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.Normal,
                            ),
                        )
                        dictionaryResults(
                            suppressDuplicateOnlineSenses(offline, online), headingWord, headerPhonetics, online = true,
                            expandedGroups = expandedGroups, toggleGroup = toggleGroup,
                        )
                        if (online == DictionaryResult.Unavailable || online == DictionaryResult.RateLimited) {
                            TextButton(onClick = {
                                online = null
                                onlineRequest++
                            }) { Text(stringResource(R.string.dictionary_retry_online)) }
                        }
                    }
                    DictionaryFooter(
                        onlineRequested = automatic == true || onlineRequest > 0,
                        credits = (online as? DictionaryResult.Found)?.entries.orEmpty()
                            .flatMap { it.credits }.distinct(),
                    )
                }
            }
        }
    }
}

@Composable
private fun dictionaryResults(
    result: DictionaryResult?,
    headingWord: String,
    headerPhonetics: String,
    online: Boolean,
    expandedGroups: Set<DefinitionGroup>,
    toggleGroup: (DefinitionGroup) -> Unit,
) {
    when (result) {
        null -> Text(
            stringResource(R.string.dictionary_looking_up),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        DictionaryResult.Missing -> Text(
            stringResource(if (online) R.string.dictionary_online_missing else R.string.dictionary_offline_missing),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        DictionaryResult.Unavailable -> Text(
            stringResource(if (online) R.string.dictionary_online_unavailable else R.string.dictionary_offline_unavailable),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        DictionaryResult.RateLimited -> Text(
            stringResource(R.string.dictionary_online_rate_limited),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        DictionaryResult.DuplicatesOnly -> Text(
            stringResource(R.string.dictionary_online_duplicates),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        is DictionaryResult.Contraction -> {
            Text(
                stringResource(R.string.dictionary_contraction_expansions),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            for (expansion in result.expansions) {
                Text(expansion, style = MaterialTheme.typography.bodyLarge)
            }
        }
        is DictionaryResult.Components -> {
            Text(
                stringResource(R.string.dictionary_components_note),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            if (result.likeSuffix) {
                Text(
                    stringResource(R.string.dictionary_like_suffix),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            dictionaryResults(
                DictionaryResult.Found(result.entries), headingWord, headerPhonetics, online,
                expandedGroups, toggleGroup,
            )
        }
        is DictionaryResult.Found -> for ((entryIndex, entry) in result.entries.withIndex()) {
            val showWord = entry.word != headingWord
            val entryPhonetics = entry.phonetics.filter { it != headerPhonetics }
            if (showWord || entryPhonetics.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (showWord) {
                        Text(
                            entry.word,
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                    if (entryPhonetics.isNotEmpty()) {
                        Text(
                            entryPhonetics.joinToString("  "),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
                Spacer(modifier = Modifier.height(12.dp))
            val groups = entry.meanings.groupBy { it.partOfSpeech }.entries
            for ((groupIndex, groupMeanings) in groups.withIndex()) {
                val (part, meanings) = groupMeanings
                val groupKey = "dictionary:$online:$entryIndex:$groupIndex"
                if (part != null) {
                    Text(
                        part,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontStyle = FontStyle.Italic,
                        modifier = Modifier.semantics { heading() },
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                }
                val senses = meanings.flatMap { it.senses }
                val group = DefinitionGroup(online, entryIndex, part)
                val expanded = group in expandedGroups
                val showNumber = senses.size > 1
                val count = if (expanded) senses.size else minOf(senses.size, COLLAPSED_DEFINITION_COUNT)
                for (index in 0 until count) {
                    if (index > 0) {
                        Spacer(modifier = Modifier.height(20.dp))
                    }
                    val sense = senses[index]
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (showNumber) {
                            Text(
                                stringResource(R.string.dictionary_number, index + 1),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                sense.definition,
                                style = MaterialTheme.typography.bodyLarge.copy(
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            sense.examples.firstOrNull()?.let { example ->
                                Text(
                                    example,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontStyle = FontStyle.Italic,
                                    modifier = Modifier.padding(start = 12.dp),
                                )
                            }
                        }
                    }
                }
                if (senses.size > COLLAPSED_DEFINITION_COUNT) {
                    TextButton(onClick = { toggleGroup(group) }) {
                        Text(
                            stringResource(if (expanded) R.string.dictionary_show_less else R.string.dictionary_show_more),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun DictionaryFooter(onlineRequested: Boolean, credits: List<DictionaryCredit>) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        DictionaryNote(stringResource(R.string.dictionary_wordnet))
        if (onlineRequested) {
            val provider = stringResource(R.string.dictionary_online_provider)
            val browser = LocalUriHandler.current
            val color = MaterialTheme.colorScheme.onSurfaceVariant
            val linkStyles = TextLinkStyles(style = SpanStyle(color = color, textDecoration = TextDecoration.Underline))
            Text(
                text = buildAnnotatedString {
                    append(provider)
                    for (credit in credits) {
                        append(" · ")
                        withLink(LinkAnnotation.Url(credit.url, linkStyles) {
                            runCatching { browser.openUri(credit.url) }
                        }) {
                            append(credit.name)
                        }
                    }
                },
                color = color,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun DictionaryNote(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}
