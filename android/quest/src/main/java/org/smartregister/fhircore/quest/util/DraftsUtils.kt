package org.smartregister.fhircore.quest.util

import ca.uhn.fhir.parser.IParser
import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.smartregister.fhircore.engine.util.SharedPreferenceKey
import org.smartregister.fhircore.engine.util.SharedPreferencesHelper
import org.smartregister.fhircore.engine.util.extension.extractLogicalIdUuid
import timber.log.Timber

object DraftsUtils {
  fun getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper: SharedPreferencesHelper): String {
    return try {
      sharedPreferencesHelper.read<String>(SharedPreferenceKey.DRAFTS.name, true).orEmpty()
    } catch (exception: Exception) {
      Timber.e(exception, "Error getAllDraftsJsonFromSharedPreferences")
      ""
    }
  }

  fun parseDraftResponses(parser: IParser, draftResponsesJson: String?): Bundle? {
    return if (draftResponsesJson.isNullOrEmpty()) {
      null
    } else {
      try {
        parser.parseResource(draftResponsesJson) as Bundle
      } catch (exception: Exception) {
        Timber.e(exception, "Error parsing draft responses")
        null
      }
    }
  }

  fun removeDraftFromBundle(bundle: Bundle, resourceId: String): Bundle {
    val targetLogicalId = resourceId.extractLogicalIdUuid()
    bundle.entry?.removeAll { it.resource?.id?.extractLogicalIdUuid() == targetLogicalId }
    return bundle
  }

  fun saveBundleToSharedPreferences(sharedPreferencesHelper: SharedPreferencesHelper, parser: IParser, bundle: Bundle) {
    val bundleJson = parser.encodeResourceToString(bundle)
    sharedPreferencesHelper.write<String>(SharedPreferenceKey.DRAFTS.name, bundleJson)
  }

  /**
   * Inserts or updates [questionnaireResponse] in the SharedPreferences drafts bundle atomically,
   * matching by logical ID and collapsing any duplicate entries with the same logical ID.
   */
  fun upsertDraft(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
    questionnaireResponse: QuestionnaireResponse,
  ) {
    synchronized(this) {
      val draftResponsesJson = getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper)
      var draftResBundle = parseDraftResponses(parser, draftResponsesJson)
      val targetLogicalId = questionnaireResponse.id.extractLogicalIdUuid()
      val entity = Bundle.BundleEntryComponent().apply { resource = questionnaireResponse }

      if (draftResBundle == null || draftResBundle.entry.isNullOrEmpty()) {
        draftResBundle = Bundle().apply { addEntry(entity) }
      } else {
        val matchingIndices =
          draftResBundle.entry.mapIndexedNotNull { index, entry ->
            if (entry.resource?.id?.extractLogicalIdUuid() == targetLogicalId) index else null
          }
        if (matchingIndices.isNotEmpty()) {
          draftResBundle.entry[matchingIndices.first()] = entity
          matchingIndices.drop(1).asReversed().forEach { duplicateIndex ->
            draftResBundle.entry.removeAt(duplicateIndex)
          }
        } else {
          draftResBundle.addEntry(entity)
        }
      }
      saveBundleToSharedPreferences(sharedPreferencesHelper, parser, draftResBundle)
    }
  }

  /**
   * Removes all draft entries whose logical ID matches any entry in [resourceIds] atomically.
   * Returns `true` if at least one matching entry was removed and persisted.
   */
  fun removeDrafts(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
    resourceIds: Collection<String>,
  ): Boolean {
    val targetLogicalIds =
      resourceIds.map { it.extractLogicalIdUuid() }.filter { it.isNotBlank() }.toSet()
    if (targetLogicalIds.isEmpty()) return false

    synchronized(this) {
      val draftResponsesJson = getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper)
      val allDrafts = parseDraftResponses(parser, draftResponsesJson) ?: return false
      val entries = allDrafts.entry ?: return false
      val removed =
        entries.removeAll { it.resource?.id?.extractLogicalIdUuid() in targetLogicalIds }
      if (removed) {
        saveBundleToSharedPreferences(sharedPreferencesHelper, parser, allDrafts)
      }
      return removed
    }
  }

  /**
   * Returns the saved draft [QuestionnaireResponse] matching [resourceId] by logical ID, or
   * `null` if no matching draft exists.
   */
  fun findDraftByLogicalId(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
    resourceId: String?,
  ): QuestionnaireResponse? {
    val targetLogicalId = resourceId?.extractLogicalIdUuid()?.takeIf { it.isNotBlank() } ?: return null
    synchronized(this) {
      val draftResponsesJson = getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper)
      val allDrafts = parseDraftResponses(parser, draftResponsesJson) ?: return null
      return allDrafts.entry
        ?.firstOrNull { it.resource?.id?.extractLogicalIdUuid() == targetLogicalId }
        ?.resource as? QuestionnaireResponse
    }
  }
}