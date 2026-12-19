package app

class InMemoryStoreSpec       extends StoreSpec with InMemory
class InMemoryConcurrencySpec extends ConcurrencySpec with InMemory
class InMemoryBackgroundSpec  extends BackgroundSpec with InMemory
class InMemoryPoliciesSpec    extends PoliciesSpec with InMemory
class InMemorySendingSpec     extends SendingSpec with InMemory
class InMemoryIsolationSpec   extends IsolationSpec with InMemory
