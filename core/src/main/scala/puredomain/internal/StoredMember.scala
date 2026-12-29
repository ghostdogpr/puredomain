package puredomain.internal

import scala.language.experimental.safe

trait StoredMember extends caps.Pure {

  /**
    * Keep the old name when renaming an object, as in `override val storageName = "Inventory"`. By default the
    * runtime uses the object's Scala name. Storage names must be unique within the model.
    */
  protected[puredomain] val storageName: String | None.type = None
}
