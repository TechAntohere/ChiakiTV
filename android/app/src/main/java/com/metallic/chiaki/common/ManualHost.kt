// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.common

import androidx.room.*
import io.reactivex.Completable
import io.reactivex.Flowable
import io.reactivex.Single

@Entity(tableName = "manual_host",
	foreignKeys = [
	ForeignKey(
		entity = RegisteredHost::class,
		parentColumns = ["id"],
		childColumns = ["registered_host"],
		onDelete = ForeignKey.SET_NULL
	)
])
data class ManualHost(
	@PrimaryKey(autoGenerate = true) val id: Long = 0,
	val host: String,
	@ColumnInfo(name = "registered_host") val registeredHost: Long?
)

data class ManualHostAndRegisteredHost(
	@Embedded(prefix = "manual_host_") val manualHost: ManualHost,
	@Embedded val registeredHost: RegisteredHost?
)

@Dao
interface ManualHostDao
{
	@Query("SELECT * FROM manual_host WHERE id = :id")
	fun getById(id: Long): Single<ManualHost>

	@Query("""SELECT
			manual_host.id as manual_host_id,
			manual_host.host as manual_host_host,
			manual_host.registered_host as manual_host_registered_host,
			registered_host.*
		FROM manual_host LEFT OUTER JOIN registered_host ON manual_host.registered_host = registered_host.id WHERE manual_host.id = :id""")
	fun getByIdWithRegisteredHost(id: Long): Single<ManualHostAndRegisteredHost>

	@Query("SELECT * FROM manual_host")
	fun getAll(): Flowable<List<ManualHost>>

	@Query("UPDATE manual_host SET registered_host = :registeredHostId WHERE id = :manualHostId")
	fun assignRegisteredHost(manualHostId: Long, registeredHostId: Long?): Completable

	@Insert
	fun insert(host: ManualHost): Completable

	@Delete
	fun delete(host: ManualHost): Completable

	@Update
	fun update(host: ManualHost): Completable

	@Query("SELECT * FROM manual_host")
	fun listNow(): List<ManualHost>

	@Insert
	fun insertNow(host: ManualHost): Long

	@Update
	fun updateNow(host: ManualHost)

	@Delete
	fun deleteNow(host: ManualHost)
}

/** Saves a console that was just linked, in place of its older link. [address]: typed by hand, kept so the console can be
 *  reached where it isn't found by itself. Without one, an address saved for it earlier stays with it. */
fun AppDatabase.saveLinked(console: RegisteredHost, address: String? = null): Completable = Completable.fromAction {
	runInTransaction {
		val before = registeredHostDao().idsNow(console.serverMac)
		val entries = manualHostDao().listNow().filter { (it.registeredHost != null && it.registeredHost in before) || it.host == address }
		registeredHostDao().deleteNow(console.serverMac)
		val id = registeredHostDao().insertNow(console)
		if(address == null)
			entries.forEach { manualHostDao().updateNow(it.copy(registeredHost = id)) }
		else
		{
			entries.forEach { manualHostDao().deleteNow(it) }
			manualHostDao().insertNow(ManualHost(host = address, registeredHost = id))
		}
	}
}

/** This device forgets the console: its link, and the address typed for it. */
fun AppDatabase.removeLinked(mac: MacAddress): Completable = Completable.fromAction {
	runInTransaction {
		val ids = registeredHostDao().idsNow(mac)
		manualHostDao().listNow().filter { it.registeredHost != null && it.registeredHost in ids }.forEach { manualHostDao().deleteNow(it) }
		registeredHostDao().deleteNow(mac)
	}
}
