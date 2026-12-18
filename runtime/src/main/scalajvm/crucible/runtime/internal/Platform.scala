package crucible.runtime.internal

/**
  * How the `Background` of the JVM starts its threads, which are virtual, and logs what fails.
  */
private[runtime] object Platform {
  private lazy val logger = System.getLogger("crucible.runtime")

  def thread(name: String)(body: Runnable^): Thread = Thread.ofVirtual().name(name).start(body)

  def log(message: String, error: Throwable): Unit = logger.log(System.Logger.Level.ERROR, message, error)
}
