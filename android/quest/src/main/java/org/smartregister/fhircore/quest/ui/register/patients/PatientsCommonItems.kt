package org.smartregister.fhircore.quest.ui.register.patients

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.android.fhir.datacapture.extensions.asStringValue
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.smartregister.fhircore.quest.R
import org.smartregister.fhircore.engine.ui.theme.LightColors
import org.smartregister.fhircore.quest.theme.Body16Normal
import org.smartregister.fhircore.quest.theme.Colors.BRANDEIS_BLUE
import org.smartregister.fhircore.quest.theme.Colors.CRAYOLA
import org.smartregister.fhircore.quest.theme.Colors.CRAYOLA_LIGHT
import org.smartregister.fhircore.quest.theme.Colors.FEMALE_ICON_PINK
import org.smartregister.fhircore.quest.theme.body18Medium
import org.smartregister.fhircore.quest.theme.bodyExtraBold
import org.smartregister.fhircore.quest.theme.bodyNormal
import org.smartregister.fhircore.quest.ui.main.components.FILTER
import org.smartregister.fhircore.quest.ui.questionnaire.QuestionnaireViewModel
import org.smartregister.fhircore.quest.ui.register.components.EmptyStateSection
import org.smartregister.fhircore.quest.util.OpensrpDateUtils.convertToDate

/** Shown in place of the drafts while there are none to list: still loading, failed, or truly none. */
@Composable
internal fun DraftsPlaceholder(loadState: DraftsLoadState, onRetry: () -> Unit) {
    if (loadState == DraftsLoadState.LOADED) {
        EmptyStateSection(
            isFetchingPatients = false,
            textLabel = stringResource(id = R.string.no_draft_patients),
            icon = painterResource(id = R.drawable.ic_cases_draft),
        )
        return
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(300.dp)
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (loadState == DraftsLoadState.LOADING) {
            CircularProgressIndicator(
                modifier = Modifier.size(48.dp),
                strokeWidth = 4.dp,
                color = LightColors.primary,
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(text = stringResource(id = R.string.loading_drafts), style = Body16Normal())
        } else {
            Text(text = stringResource(id = R.string.drafts_load_failed), style = Body16Normal())
            TextButton(onClick = onRetry) {
                Text(
                    text = stringResource(id = org.smartregister.fhircore.engine.R.string.try_again),
                    color = LightColors.primary,
                )
            }
        }
    }
}

@Composable
internal fun DraftsItem(
    response: QuestionnaireResponse,
    modifier: Modifier,
    viewModel: RegisterViewModel,
    onEditResponse: (QuestionnaireResponse) -> Unit,
    onDeleteResponse: (String, Boolean) -> Unit,
) {
    val givenName = findDraftGivenName(response)
    val result = response.item?.firstOrNull()?.item.takeIf { (it?.size ?: 0) >= 2 }
    val legacyTitle = result?.getOrNull(1)?.answer?.firstOrNull()?.value?.asStringValue()?.takeIf { it.isNotBlank() }
    val title = givenName ?: legacyTitle ?: stringResource(id = R.string.unfinished_screening)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RoundedCornerShape(4.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
    ) {
        Box(modifier = modifier.background(Color.White)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp)
                    .background(Color.White),
            ) {
                Row {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_draft),
                        contentDescription = FILTER,
                        modifier = Modifier.padding(8.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Column {
                        Row {
                            Text(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 8.dp, top = 8.dp),
                                text = title,
                                style = body18Medium().copy(color = CRAYOLA),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Box(
                                modifier = Modifier.clickable { onEditResponse(response) },
                            ) {
                                Image(
                                    modifier = Modifier.padding(8.dp),
                                    painter = painterResource(id = R.drawable.edit_draft),
                                    contentDescription = FILTER,
                                )
                            }
                            Box(
                                modifier = modifier.clickable {
                                    onDeleteResponse(response.id, true)
                                },
                            ) {
                                Icon(
                                    modifier = Modifier.padding(8.dp),
                                    painter = painterResource(id = R.drawable.ic_delete_draft),
                                    contentDescription = FILTER,
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(bottom = 8.dp),
                        ) {
                            Text(
                                text = stringResource(id = R.string.created),
                                style = bodyExtraBold(fontSize = 14.sp).copy(color = CRAYOLA_LIGHT),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = convertToDate(response.meta.lastUpdated),
                                style = bodyNormal(14.sp).copy(color = CRAYOLA_LIGHT),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SyncedPatientCardItem(
    patient: RegisterViewModel.PatientSummary,
    // null = sync status not yet checked - show no icon rather than defaulting to "pending".
    isSynced: Boolean? = null,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RoundedCornerShape(4.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
    ) {
        Box(modifier = Modifier.background(Color.White)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .background(Color.White),
            ) {
                Row(
                    modifier = Modifier.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(
                        painter = painterResource(
                            id = if (patient.isFemale) R.drawable.ic_patient_female else R.drawable.ic_patient_male,
                        ),
                        contentDescription = FILTER,
                        tint = if (patient.isFemale) FEMALE_ICON_PINK else BRANDEIS_BLUE,
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        val nameSuffixParts = listOfNotNull(patient.genderLetter, patient.ageYears)
                        val nameSuffix = if (nameSuffixParts.isNotEmpty()) {
                            ", " + nameSuffixParts.joinToString(", ")
                        } else {
                            ""
                        }
                        Row {
                            Text(
                                text = patient.fullName,
                                style = body18Medium(),
                                color = BRANDEIS_BLUE,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (nameSuffix.isNotEmpty()) {
                                Text(
                                    text = nameSuffix,
                                    style = body18Medium(),
                                    color = BRANDEIS_BLUE,
                                    maxLines = 1,
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        PatientDetailRow(
                            label = stringResource(id = R.string.unique_id_label),
                            value = patient.uniqueId ?: stringResource(id = R.string.not_available),
                            valueLetterSpacing = 1.5.sp,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        PatientDetailRow(
                            label = stringResource(id = R.string.visited),
                            value = patient.visitedDateFormatted,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        PatientDetailRow(
                            label = stringResource(id = R.string.phone_label),
                            value = patient.phoneNumber ?: stringResource(id = R.string.not_available),
                            valueLetterSpacing = 1.5.sp,
                            trailingIcon = isSynced?.let { synced ->
                                {
                                    Icon(
                                        painter = painterResource(
                                            id = if (synced) R.drawable.ic_done_all else R.drawable.ic_schedule,
                                        ),
                                        contentDescription = stringResource(
                                            id = if (synced) R.string.case_synced else R.string.case_sync_pending,
                                        ),
                                        tint = CRAYOLA_LIGHT,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PatientDetailRow(
    label: String,
    value: String,
    // Figma: labels use Body2Bold (0.2sp tracking); values use Body2 (0.2sp) except Ref ID/Phone,
    // which use Body2Numeric (1.5sp) for the digit strings.
    valueLetterSpacing: TextUnit = 0.2.sp,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = label,
            style = bodyExtraBold(fontSize = 14.sp).copy(color = CRAYOLA_LIGHT, letterSpacing = 0.2.sp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            style = bodyNormal(14.sp).copy(color = CRAYOLA_LIGHT, letterSpacing = valueLetterSpacing),
            // Matches the Figma row's flex-[1_0_0] value: fills the remaining row width so a
            // trailing icon (sync status) lands flush at the card's end, not hugging the text.
            modifier = Modifier.weight(1f),
        )
        if (trailingIcon != null) {
            Spacer(modifier = Modifier.width(8.dp))
            trailingIcon()
        }
    }
}

@Composable
fun getSyncImageList(imageCount: Int): String =
    stringResource(id = R.string.image_left, imageCount.toString())

@Composable
fun getPatientsCount(patientsCount: Int): String =
    stringResource(id = R.string.patients_left, patientsCount.toString())

internal fun findDraftGivenName(response: QuestionnaireResponse): String? {
    fun search(items: List<QuestionnaireResponse.QuestionnaireResponseItemComponent>): String? {
        items.forEach { item ->
            if (item.linkId == QuestionnaireViewModel.PATIENT_GIVEN_NAME_LINK_ID) {
                val value =
                    item.answer
                        .firstOrNull()
                        ?.value
                        ?.asStringValue()
                        ?.trim()
                        ?.takeIf { it.isNotBlank() }
                if (value != null) return value
            }
            search(item.item)?.let { return it }
            item.answer.forEach { answer ->
                search(answer.item)?.let { return it }
            }
        }
        return null
    }
    return search(response.item)
}