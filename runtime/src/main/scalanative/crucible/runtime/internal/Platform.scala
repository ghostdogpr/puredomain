package crucible.runtime.internal

/**
  * How the `Background` of Scala Native starts its threads, which are platform threads since it has no virtual ones, and
  * logs what fails.
  */
private[runtime] object Platform {

  // A daemon, as a virtual thread is on the JVM, so that a runtime that isn't closed doesn't keep the process alive.
  def thread(name: String)(body: Runnable^): Thread = {
    val thread = new Thread(body, name)
    thread.setDaemon(true)
    thread.start()
    thread
  }

  def log(message: String, error: Throwable): Unit = {
    System.err.println(message)
    error.printStackTrace()
  }
}
