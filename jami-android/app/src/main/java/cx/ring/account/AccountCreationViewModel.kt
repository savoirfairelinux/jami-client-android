package cx.ring.account

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import cx.ring.utils.BitmapUtils
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.schedulers.Schedulers
import net.jami.model.AccountCreationModel

class AccountCreationViewModel: ViewModel() {
    var model = AccountCreationModel()

    fun saveProfile(update: (name: String, image: String, fileType: String) -> Unit): Completable {
        val name = model.fullName
        val photo = model.photo as? Bitmap
        return Completable.fromAction {
            if (photo == null) {
                update(name, "", "")
            } else {
                val image = checkNotNull(BitmapUtils.bitmapToBase64(photo)) { "Could not encode profile photo" }
                update(name, image, "PNG")
            }
        }.subscribeOn(Schedulers.computation())
    }
}