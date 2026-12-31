package com.screenlake.data.database.entity

import androidx.annotation.Keep
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Entity class representing a panel invite.
 *
 * @property id_dynanmo The DynamoDB ID of the panel invite.
 * @property email The email associated with the panel invite.
 * @property panel_id The panel ID.
 * @property tenant_id The tenant ID.
 * @property item_status The status of the item.
 * @property panel_name The name of the panel.
 * @property upload_images Indicates if images should be uploaded.
 * @property created_time The time the panel invite was created.
 * @property id The unique identifier of the panel invite.
 */
@Keep
@Entity(tableName = "panel_table")
class PanelInviteEntity(
    var id_dynanmo: String,
    var email: String,
    var panel_id: String,
    var tenant_id: String,
    var item_status: String,
    var panel_name: String? = null,
    var upload_images: Boolean = false,
    var created_time: String? = null
) {
    @PrimaryKey(autoGenerate = true)
    var id: Int? = null
}
