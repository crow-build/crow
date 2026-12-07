package crow.agent.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import crow.agent.ContactSummary
import crow.agent.ContactsBackend
import crow.agent.ContactsOutcome
import crow.agent.DeviceDataTools
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Android [ContactsBackend] querying [ContactsContract.CommonDataKinds.Phone],
 * [ContactsContract.CommonDataKinds.Email], and [ContactsContract.CommonDataKinds.Organization]
 * on [io] (`RAVEN-R8.md` §6.1).
 *
 * Checks `READ_CONTACTS` before touching `ContentResolver`, caps every search to at most
 * [DeviceDataTools.MAX_CONTACTS_RESULTS] (20) contacts, and never throws on permission revocation
 * or provider errors.
 *
 * @param context Any context; the application context is used.
 * @param io Background dispatcher where `ContentResolver` queries run.
 */
public class AndroidContactsBackend(
    context: Context,
    private val io: CoroutineContext = Dispatchers.IO,
) : ContactsBackend {
    private val app: Context = context.applicationContext ?: context

    override suspend fun search(query: String, limit: Int): ContactsOutcome {
        if (!hasReadContacts()) return ContactsOutcome.PermissionDenied
        val needle = query.trim()
        if (needle.isEmpty()) return ContactsOutcome.Found(emptyList())
        val cap = limit.coerceIn(1, DeviceDataTools.MAX_CONTACTS_RESULTS)

        return withContext(io) {
            try {
                queryContacts(needle, cap)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: SecurityException) {
                ContactsOutcome.PermissionDenied
            } catch (_: Exception) {
                ContactsOutcome.Unavailable
            }
        }
    }

    private fun hasReadContacts(): Boolean =
        runCatching {
            app.checkSelfPermission(Manifest.permission.READ_CONTACTS) ==
                PackageManager.PERMISSION_GRANTED
        }
            .getOrDefault(false)

    private fun queryContacts(needle: String, cap: Int): ContactsOutcome {
        val resolver = app.contentResolver
        val likeArg = "%$needle%"
        val matchIds = LinkedHashMap<Long, String>()

        val searchCursor =
            resolver.query(
                ContactsContract.Data.CONTENT_URI,
                SEARCH_PROJECTION,
                SEARCH_SELECTION,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE,
                    ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE,
                    ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE,
                    likeArg,
                    likeArg,
                ),
                SORT_ORDER,
            ) ?: return ContactsOutcome.Unavailable

        searchCursor.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.Data.CONTACT_ID)
            val nameIdx = cursor.getColumnIndex(ContactsContract.Data.DISPLAY_NAME)
            val data1Idx = cursor.getColumnIndex(ContactsContract.Data.DATA1)
            if (idIdx < 0) return ContactsOutcome.Unavailable

            while (cursor.moveToNext() && matchIds.size < cap) {
                val contactId = cursor.getLong(idIdx)
                val displayName = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim().orEmpty() else ""
                val data1 = if (data1Idx >= 0) cursor.getString(data1Idx)?.trim().orEmpty() else ""
                // Verify literal substring match in Kotlin so '%' or '_' in needle never widens results.
                if (
                    !displayName.contains(needle, ignoreCase = true) &&
                        !data1.contains(needle, ignoreCase = true)
                ) {
                    continue
                }
                if (contactId !in matchIds) {
                    matchIds[contactId] = displayName
                } else if (matchIds[contactId].isNullOrEmpty() && displayName.isNotEmpty()) {
                    matchIds[contactId] = displayName
                }
            }
        }

        if (matchIds.isEmpty()) return ContactsOutcome.Found(emptyList())

        val builders = LinkedHashMap<Long, ContactBuilder>(matchIds.size)
        for ((id, name) in matchIds) {
            builders[id] = ContactBuilder(name)
        }

        val idPlaceholders = matchIds.keys.joinToString(",") { "?" }
        val detailSelection =
            "${ContactsContract.Data.CONTACT_ID} IN ($idPlaceholders) AND " +
                "${ContactsContract.Data.MIMETYPE} IN (?, ?, ?)"
        val detailArgs =
            ArrayList<String>(matchIds.size + 3).apply {
                for (id in matchIds.keys) add(id.toString())
                add(ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                add(ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)
                add(ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE)
            }

        val detailCursor =
            resolver.query(
                ContactsContract.Data.CONTENT_URI,
                DETAIL_PROJECTION,
                detailSelection,
                detailArgs.toTypedArray(),
                null,
            ) ?: return ContactsOutcome.Unavailable

        detailCursor.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.Data.CONTACT_ID)
            val nameIdx = cursor.getColumnIndex(ContactsContract.Data.DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(ContactsContract.Data.MIMETYPE)
            val data1Idx = cursor.getColumnIndex(ContactsContract.Data.DATA1)
            val data4Idx = cursor.getColumnIndex(ContactsContract.Data.DATA4)
            if (idIdx < 0 || mimeIdx < 0 || data1Idx < 0) return ContactsOutcome.Unavailable

            while (cursor.moveToNext()) {
                val contactId = cursor.getLong(idIdx)
                val builder = builders[contactId] ?: continue
                if (nameIdx >= 0 && builder.displayName.isBlank()) {
                    val name = cursor.getString(nameIdx)?.trim().orEmpty()
                    if (name.isNotEmpty()) builder.displayName = name
                }
                val mime = cursor.getString(mimeIdx) ?: continue
                val data1 = cursor.getString(data1Idx)?.trim().orEmpty()
                when (mime) {
                    ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE ->
                        if (data1.isNotEmpty() && builder.phones.size < MAX_VALUES_PER_FIELD) {
                            builder.phones += data1
                        }
                    ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE ->
                        if (data1.isNotEmpty() && builder.emails.size < MAX_VALUES_PER_FIELD) {
                            builder.emails += data1
                        }
                    ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE -> {
                        if (builder.organization == null) {
                            val title = if (data4Idx >= 0) cursor.getString(data4Idx)?.trim().orEmpty() else ""
                            builder.organization =
                                when {
                                    data1.isNotEmpty() && title.isNotEmpty() -> "$data1 ($title)"
                                    data1.isNotEmpty() -> data1
                                    title.isNotEmpty() -> title
                                    else -> null
                                }
                        }
                    }
                }
            }
        }

        val summaries =
            builders.values.map { b ->
                ContactSummary(
                    displayName = b.displayName.ifBlank { "(Unnamed contact)" },
                    phones = b.phones.toList(),
                    emails = b.emails.toList(),
                    organization = b.organization,
                )
            }
        return ContactsOutcome.Found(summaries)
    }

    private class ContactBuilder(var displayName: String) {
        val phones = LinkedHashSet<String>()
        val emails = LinkedHashSet<String>()
        var organization: String? = null
    }

    private companion object {
        const val MAX_VALUES_PER_FIELD = 10

        val SEARCH_PROJECTION =
            arrayOf(
                ContactsContract.Data.CONTACT_ID,
                ContactsContract.Data.DISPLAY_NAME,
                ContactsContract.Data.DATA1,
            )

        val DETAIL_PROJECTION =
            arrayOf(
                ContactsContract.Data.CONTACT_ID,
                ContactsContract.Data.DISPLAY_NAME,
                ContactsContract.Data.MIMETYPE,
                ContactsContract.Data.DATA1,
                ContactsContract.Data.DATA4,
            )

        const val SEARCH_SELECTION =
            "${ContactsContract.Data.MIMETYPE} IN (?, ?, ?) AND " +
                "(${ContactsContract.Data.DISPLAY_NAME} LIKE ? OR ${ContactsContract.Data.DATA1} LIKE ?)"

        const val SORT_ORDER = "${ContactsContract.Data.DISPLAY_NAME} ASC"
    }
}
