/*
 * Copyright (c) Kuba Szczodrzyński 2022-10-17.
 */

package eu.mikus.edziennik.ui.base.enums

import androidx.annotation.StringRes
import androidx.fragment.app.Fragment
import com.mikepenz.iconics.typeface.IIcon
import com.mikepenz.iconics.typeface.library.community.material.CommunityMaterial
import eu.szkolny.font.SzkolnyFont
import eu.mikus.edziennik.R
import eu.mikus.edziennik.data.db.enums.FeatureType
import eu.mikus.edziennik.data.db.enums.MetadataType
import eu.mikus.edziennik.ui.agenda.AgendaFragment
import eu.mikus.edziennik.ui.announcements.AnnouncementsFragment
import eu.mikus.edziennik.ui.attendance.AttendanceFragment
import eu.mikus.edziennik.ui.behaviour.BehaviourFragment
import eu.mikus.edziennik.ui.grades.GradesListFragment
import eu.mikus.edziennik.ui.grades.editor.GradesEditorFragment
import eu.mikus.edziennik.ui.home.HomeFragment
import eu.mikus.edziennik.ui.homework.HomeworkFragment
import eu.mikus.edziennik.ui.lab.LabFragment
import eu.mikus.edziennik.ui.messages.compose.MessagesComposeFragment
import eu.mikus.edziennik.ui.messages.list.MessagesFragment
import eu.mikus.edziennik.ui.messages.single.MessageFragment
import eu.mikus.edziennik.ui.notes.NotesFragment
import eu.mikus.edziennik.ui.notifications.NotificationsListFragment
import eu.mikus.edziennik.ui.settings.SettingsFragment
import eu.mikus.edziennik.ui.teachers.TeachersListFragment
import eu.mikus.edziennik.ui.timetable.TimetableFragment

enum class NavTarget(
    val id: Int,
    val fragmentClass: Class<out Fragment>?,
    val location: NavTargetLocation = NavTargetLocation.NOWHERE,
    @StringRes val nameRes: Int,
    @StringRes val descriptionRes: Int? = null,
    @StringRes val titleRes: Int? = null,
    val icon: IIcon? = null,
    val popTo: NavTarget? = null,
    val badgeType: MetadataType? = null,
    val featureType: FeatureType? = null,
    val devModeOnly: Boolean = false,
) {
    HOME(
        id = 1,
        fragmentClass = HomeFragment::class.java,
        location = NavTargetLocation.DRAWER,
        nameRes = R.string.menu_home_page,
        titleRes = R.string.app_name,
        icon = CommunityMaterial.Icon2.cmd_home_outline,
    ),
    TIMETABLE(
        id = 11,
        fragmentClass = TimetableFragment::class.java,
        location = NavTargetLocation.DRAWER,
        nameRes = R.string.menu_timetable,
        icon = CommunityMaterial.Icon3.cmd_timetable,
        popTo = HOME,
        badgeType = MetadataType.LESSON_CHANGE,
        featureType = FeatureType.TIMETABLE,
    ),
    AGENDA(
        id = 12,
        fragmentClass = AgendaFragment::class.java,
        location = NavTargetLocation.DRAWER,
        nameRes = R.string.menu_agenda,
        icon = CommunityMaterial.Icon.cmd_calendar_outline,
        popTo = HOME,
        badgeType = MetadataType.EVENT,
        featureType = FeatureType.AGENDA,
    ),
    GRADES(
        id = 13,
        fragmentClass = GradesListFragment::class.java,
        location = NavTargetLocation.DRAWER,
        nameRes = R.string.menu_grades,
        icon = CommunityMaterial.Icon3.cmd_numeric_5_box_outline,
        popTo = HOME,
        badgeType = MetadataType.GRADE,
        featureType = FeatureType.GRADES,
    ),
    MESSAGES(
        id = 17,
        fragmentClass = MessagesFragment::class.java,
        location = NavTargetLocation.DRAWER,
        nameRes = R.string.menu_messages,
        icon = CommunityMaterial.Icon.cmd_email_outline,
        popTo = HOME,
        badgeType = MetadataType.MESSAGE,
        featureType = FeatureType.MESSAGES_INBOX,
    ),
    HOMEWORK(
        id = 14,
        fragmentClass = HomeworkFragment::class.java,
        location = NavTargetLocation.DRAWER,
        nameRes = R.string.menu_homework,
        icon = SzkolnyFont.Icon.szf_notebook_outline,
        popTo = HOME,
        badgeType = MetadataType.HOMEWORK,
        featureType = FeatureType.HOMEWORK,
    ),
    BEHAVIOUR(
        id = 15,
        fragmentClass = BehaviourFragment::class.java,
        location = NavTargetLocation.DRAWER,
        nameRes = R.string.menu_notices,
        icon = CommunityMaterial.Icon.cmd_emoticon_outline,
        popTo = HOME,
        badgeType = MetadataType.NOTICE,
        featureType = FeatureType.BEHAVIOUR,
    ),
    ATTENDANCE(
        id = 16,
        fragmentClass = AttendanceFragment::class.java,
        location = NavTargetLocation.DRAWER,
        nameRes = R.string.menu_attendance,
        icon = CommunityMaterial.Icon.cmd_calendar_remove_outline,
        popTo = HOME,
        badgeType = MetadataType.ATTENDANCE,
        featureType = FeatureType.ATTENDANCE,
    ),
    ANNOUNCEMENTS(
        id = 18,
        fragmentClass = AnnouncementsFragment::class.java,
        location = NavTargetLocation.DRAWER,
        nameRes = R.string.menu_announcements,
        icon = CommunityMaterial.Icon.cmd_bullhorn_outline,
        popTo = HOME,
        badgeType = MetadataType.ANNOUNCEMENT,
        featureType = FeatureType.ANNOUNCEMENTS,
    ),
    NOTES(
        id = 23,
        fragmentClass = NotesFragment::class.java,
        location = NavTargetLocation.DRAWER_MORE,
        nameRes = R.string.menu_notes,
        icon = CommunityMaterial.Icon3.cmd_text_box_multiple_outline,
    ),
    TEACHERS(
        id = 22,
        fragmentClass = TeachersListFragment::class.java,
        location = NavTargetLocation.DRAWER_MORE,
        nameRes = R.string.menu_teachers,
        icon = CommunityMaterial.Icon3.cmd_shield_account_outline,
    ),
    NOTIFICATIONS(
        id = 20,
        fragmentClass = NotificationsListFragment::class.java,
        location = NavTargetLocation.DRAWER_BOTTOM,
        nameRes = R.string.menu_notifications,
        icon = CommunityMaterial.Icon.cmd_bell_ring_outline,
        popTo = HOME,
    ),
    SETTINGS(
        id = 101,
        fragmentClass = SettingsFragment::class.java,
        location = NavTargetLocation.DRAWER_BOTTOM,
        nameRes = R.string.menu_settings,
        icon = CommunityMaterial.Icon.cmd_cog_outline,
    ),
    LAB(
        id = 1000,
        fragmentClass = LabFragment::class.java,
        location = NavTargetLocation.DRAWER_BOTTOM,
        nameRes = R.string.menu_lab,
        icon = CommunityMaterial.Icon2.cmd_flask_outline,
        popTo = HOME,
        devModeOnly = true,
    ),
    PROFILE_ADD(
        id = 200,
        fragmentClass = null,
        location = NavTargetLocation.PROFILE_LIST,
        nameRes = R.string.menu_add_new_profile,
        descriptionRes = R.string.drawer_add_new_profile_desc,
        icon = CommunityMaterial.Icon3.cmd_plus,
    ),
    PROFILE_MARK_AS_READ(
        id = 204,
        fragmentClass = null,
        location = NavTargetLocation.PROFILE_LIST,
        nameRes = R.string.menu_mark_everything_as_read,
        icon = CommunityMaterial.Icon.cmd_eye_check_outline,
    ),
    PROFILE_SYNC_ALL(
        id = 201,
        fragmentClass = null,
        location = NavTargetLocation.PROFILE_LIST,
        nameRes = R.string.menu_sync_all,
        icon = CommunityMaterial.Icon.cmd_download_outline,
    ),
    GRADES_EDITOR(
        id = 501,
        fragmentClass = GradesEditorFragment::class.java,
        nameRes = R.string.menu_grades_editor,
    ),
    MESSAGE(
        id = 503,
        fragmentClass = MessageFragment::class.java,
        nameRes = R.string.menu_message,
        popTo = MESSAGES,
    ),
    MESSAGE_COMPOSE(
        id = 504,
        fragmentClass = MessagesComposeFragment::class.java,
        nameRes = R.string.menu_message_compose,
    );

    /**
     * Whether dev mode permits *reaching* this target. The `featureType` axis is separate - see
     * `ShellPolicy.hasUIFeature`, which sits right below the dev-mode check at `ShellPolicy.kt:300`.
     *
     * The route has to refuse a dev-only target even though the drawer already hides it
     * (`ShellPolicy.kt:298`): LAB renders the stored credentials as an editable tree and offers
     * one-tap destructive DB actions. Since Phase 40 deleted `DEBUG`, LAB is the only `devModeOnly`
     * target left.
     *
     * The three `asNavTargetOrNull` decoders - the notifications widget, the v3 config migration and
     * the Room converter - must keep resolving dev targets, or a dev-mode user's saved state stops
     * round-tripping, so they do not call this. The drawer, sheet and mini-menu filters still spell
     * the rule inline; all three now call this instead - `ShellPolicy.kt:298`,
     * `MainActivity.kt:437` and `MiniMenuConfigDialog.kt:40`.
     */
    fun isAvailable(devMode: Boolean) = !devModeOnly || devMode
}
