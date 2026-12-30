/// The priority of a connection.
enum ConnectionPriority {
  /// The default of the system.
  balanced,

  /// A short connection interval: fast, at the cost of the battery.
  high,

  /// A long connection interval: slow, saves the battery.
  lowPower,
}
