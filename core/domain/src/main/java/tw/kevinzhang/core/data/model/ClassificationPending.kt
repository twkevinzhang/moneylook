package tw.kevinzhang.core.data.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "classification_pending", indices = [Index(value = ["runId"])])
data class ClassificationPending(@PrimaryKey val transferId: String, val runId: String)
