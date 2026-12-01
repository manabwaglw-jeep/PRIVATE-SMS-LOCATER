import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:geolocator/geolocator.dart';
import 'package:permission_handler/permission_handler.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  runApp(const PhoneLocatorApp());
}

class PhoneLocatorApp extends StatelessWidget {
  const PhoneLocatorApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Phone Locator',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        colorScheme: ColorScheme.fromSeed(seedColor: Colors.teal),
        useMaterial3: true,
      ),
      home: const HomeScreen(),
    );
  }
}

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key});

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> with WidgetsBindingObserver {
  final TextEditingController _phoneController = TextEditingController();
  final TextEditingController _commandController = TextEditingController(
    text: 'FIND',
  );

  bool _isLocatorEnabled = false;
  String _statusMessage = 'Locator is disabled. Configure your settings below.';

  // Permission & reliability statuses
  Map<Permission, PermissionStatus> _permissionStatuses = {};
  bool? _isIgnoringBatteryOptimizations;

  // GPS state
  bool _isFetchingLocation = false;
  String? _lastLocation;

  // SMS activity log (from native BroadcastReceiver / Service)
  static const _smsChannel = MethodChannel('com.example.phone_locator/sms');
  String? _lastSmsSender;
  String? _lastSmsTime;
  String? _lastSmsStatus;

  static const List<Permission> _requiredPermissions = [
    Permission.sms,
    Permission.locationWhenInUse,
    Permission.notification,
  ];

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _loadSettings();
    _checkPermissions();
    _checkBatteryOptimization();
    _loadLastSmsEvent();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _phoneController.dispose();
    _commandController.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _checkPermissions();
      _checkBatteryOptimization();
      _loadLastSmsEvent();
    }
  }

  Future<void> _loadSettings() async {
    final prefs = await SharedPreferences.getInstance();
    if (!mounted) return;
    setState(() {
      _phoneController.text = prefs.getString('authorized_phone') ?? '';
      _commandController.text = prefs.getString('secret_command') ?? 'FIND';
      _isLocatorEnabled = prefs.getBool('locator_enabled') ?? false;
      _updateStatusMessage();
    });
  }

  Future<void> _saveSettings() async {
    final phone = _phoneController.text.trim();
    final command = _commandController.text.trim();
    final digitsOnly = phone.replaceAll(RegExp(r'[^0-9]'), '');

    if (digitsOnly.length < 7) {
      _showSnackBar(
        'Please enter a valid iPhone number with at least 7 digits (include country code).',
      );
      return;
    }

    if (command.isEmpty) {
      _showSnackBar('Please enter a secret SMS command.');
      return;
    }

    final prefs = await SharedPreferences.getInstance();
    await prefs.setString('authorized_phone', phone);
    await prefs.setString('secret_command', command);

    if (!mounted) return;
    setState(() {
      _updateStatusMessage();
    });

    if (command.toUpperCase() == 'FIND') {
      _showSnackBar(
        'Settings saved! Tip: Add a PIN (like "FIND 4829") for extra security.',
      );
    } else {
      _showSnackBar('Settings saved!');
    }
  }

  Future<void> _toggleLocator(bool value) async {
    if (value) {
      final phone = _phoneController.text.trim();
      final command = _commandController.text.trim();
      if (phone.replaceAll(RegExp(r'[^0-9]'), '').length < 7 ||
          command.isEmpty) {
        _showSnackBar(
          'Save a valid iPhone number and secret command before enabling.',
        );
        return;
      }
      if (!_allPermissionsGranted) {
        _showSnackBar(
          'Grant all required permissions first so the locator can reply.',
        );
        return;
      }
    }

    final prefs = await SharedPreferences.getInstance();
    await prefs.setBool('locator_enabled', value);
    if (!mounted) return;
    setState(() {
      _isLocatorEnabled = value;
      _updateStatusMessage();
    });
  }

  void _updateStatusMessage() {
    final phone = _phoneController.text.trim();
    final command = _commandController.text.trim();
    if (_isLocatorEnabled && phone.isNotEmpty && command.isNotEmpty) {
      _statusMessage = 'ACTIVE: Listening for "$command" from $phone';
    } else if (_isLocatorEnabled) {
      _statusMessage = 'Locator is ON but settings are incomplete.';
    } else {
      _statusMessage = 'Locator is disabled.';
    }
  }

  void _showSnackBar(String message) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(content: Text(message)),
    );
  }

  Future<void> _checkPermissions() async {
    try {
      final statuses = <Permission, PermissionStatus>{};
      for (final perm in _requiredPermissions) {
        statuses[perm] = await perm.status;
      }
      if (statuses[Permission.locationWhenInUse]?.isGranted == true) {
        statuses[Permission.locationAlways] =
            await Permission.locationAlways.status;
      } else {
        statuses[Permission.locationAlways] = PermissionStatus.denied;
      }

      if (!mounted) return;
      setState(() {
        _permissionStatuses = statuses;
      });
    } catch (_) {
      // Platform plugin unavailable (e.g. widget tests)
    }
  }

  Future<void> _requestPermissions() async {
    await [
      Permission.sms,
      Permission.locationWhenInUse,
      Permission.notification,
    ].request();

    if (await Permission.locationWhenInUse.isGranted) {
      final bgStatus = await Permission.locationAlways.request();
      if (bgStatus.isPermanentlyDenied && mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text(
              'Background location denied. Enable "Allow all the time" in '
              'Settings → Apps → Phone Locator → Permissions → Location.',
            ),
            duration: Duration(seconds: 5),
          ),
        );
      }
    }

    await _checkPermissions();
  }

  // ─── Battery Optimization Methods (Milestone 9) ───

  Future<void> _checkBatteryOptimization() async {
    try {
      final ignored = await _smsChannel.invokeMethod<bool>(
        'isIgnoringBatteryOptimizations',
      );
      if (!mounted) return;
      setState(() {
        _isIgnoringBatteryOptimizations = ignored;
      });
    } catch (_) {
      // Channel unavailable (e.g. widget tests)
    }
  }

  Future<void> _requestDisableBatteryOptimization() async {
    try {
      await _smsChannel.invokeMethod('requestIgnoreBatteryOptimizations');
    } catch (e) {
      _showSnackBar('Unable to open battery settings: $e');
    }
  }

  // ─── GPS Methods ───

  Future<void> _testGps() async {
    setState(() {
      _isFetchingLocation = true;
      _lastLocation = null;
    });

    try {
      final serviceEnabled = await Geolocator.isLocationServiceEnabled();
      if (!serviceEnabled) {
        setState(() {
          _lastLocation =
              '❌ Location services are disabled. Please enable GPS in your phone settings.';
          _isFetchingLocation = false;
        });
        return;
      }

      final position = await Geolocator.getCurrentPosition(
        locationSettings: const LocationSettings(
          accuracy: LocationAccuracy.high,
          timeLimit: Duration(seconds: 15),
        ),
      );

      final lat = position.latitude.toStringAsFixed(6);
      final lon = position.longitude.toStringAsFixed(6);
      final mapsUrl = 'https://maps.google.com/?q=$lat,$lon';

      setState(() {
        _lastLocation = '📍 Lat: $lat, Lon: $lon\n🔗 $mapsUrl';
        _isFetchingLocation = false;
      });
    } catch (e) {
      setState(() {
        _lastLocation = '❌ Error: $e';
        _isFetchingLocation = false;
      });
    }
  }

  // ─── SMS Activity Methods ───

  Future<void> _loadLastSmsEvent() async {
    try {
      final result = await _smsChannel.invokeMethod('getLastSmsEvent');
      if (result != null && mounted) {
        final map = Map<String, dynamic>.from(result);
        final timeMs = map['time'] as int;
        final dateTime = DateTime.fromMillisecondsSinceEpoch(timeMs);
        setState(() {
          _lastSmsSender = map['sender'] as String?;
          _lastSmsTime =
              '${dateTime.year}-${dateTime.month.toString().padLeft(2, '0')}-'
              '${dateTime.day.toString().padLeft(2, '0')} '
              '${dateTime.hour.toString().padLeft(2, '0')}:'
              '${dateTime.minute.toString().padLeft(2, '0')}:'
              '${dateTime.second.toString().padLeft(2, '0')}';
          _lastSmsStatus = map['status'] as String?;
        });
      }
    } catch (_) {
      // Channel not available yet
    }
  }

  String _permissionLabel(Permission permission) {
    if (permission == Permission.sms) return 'SMS (Send & Receive)';
    if (permission == Permission.locationWhenInUse) {
      return 'Location (Foreground)';
    }
    if (permission == Permission.locationAlways) {
      return 'Location (Background)';
    }
    if (permission == Permission.notification) return 'Notifications';
    return permission.toString();
  }

  (IconData, Color) _statusIcon(PermissionStatus? status) {
    if (status == null) return (Icons.help_outline, Colors.grey);
    if (status.isGranted) return (Icons.check_circle, Colors.green);
    if (status.isPermanentlyDenied) return (Icons.block, Colors.red);
    return (Icons.cancel, Colors.orange);
  }

  bool get _allPermissionsGranted {
    if (_permissionStatuses.isEmpty) return false;
    return _permissionStatuses.values.every((s) => s.isGranted);
  }

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final batteryUnrestricted = _isIgnoringBatteryOptimizations == true;

    return Scaffold(
      appBar: AppBar(
        title: const Text('Personal Phone Locator'),
        backgroundColor: colorScheme.primaryContainer,
      ),
      body: SingleChildScrollView(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            // 1. Locator On/Off Card
            Card(
              color: _isLocatorEnabled
                  ? Colors.green.shade50
                  : colorScheme.surfaceContainerHighest,
              child: SwitchListTile(
                title: Text(
                  _isLocatorEnabled ? 'Locator Active' : 'Locator Disabled',
                  style: const TextStyle(fontWeight: FontWeight.bold),
                ),
                subtitle: Text(
                  _isLocatorEnabled
                      ? 'SMS location replies are enabled'
                      : 'Turn on to allow SMS location replies',
                ),
                secondary: Icon(
                  _isLocatorEnabled ? Icons.location_on : Icons.location_off,
                  color: _isLocatorEnabled ? Colors.green : Colors.grey,
                ),
                value: _isLocatorEnabled,
                onChanged: _toggleLocator,
              ),
            ),
            const SizedBox(height: 16),

            // 2. Permissions & Reliability Card
            Card(
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      children: [
                        Icon(
                          _allPermissionsGranted
                              ? Icons.verified_user
                              : Icons.shield_outlined,
                          color: _allPermissionsGranted
                              ? Colors.green
                              : Colors.orange,
                        ),
                        const SizedBox(width: 8),
                        Text(
                          'Permissions & Reliability',
                          style: Theme.of(context).textTheme.titleMedium,
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    ...[
                      Permission.sms,
                      Permission.locationWhenInUse,
                      Permission.locationAlways,
                      Permission.notification,
                    ].map((perm) {
                      final status = _permissionStatuses[perm];
                      final (icon, color) = _statusIcon(status);
                      return Padding(
                        padding: const EdgeInsets.symmetric(vertical: 4),
                        child: Row(
                          children: [
                            Icon(icon, color: color, size: 20),
                            const SizedBox(width: 8),
                            Expanded(child: Text(_permissionLabel(perm))),
                            Text(
                              status?.isGranted == true
                                  ? 'Granted'
                                  : status?.isPermanentlyDenied == true
                                  ? 'Blocked'
                                  : 'Not granted',
                              style: TextStyle(
                                color: color,
                                fontWeight: FontWeight.w500,
                              ),
                            ),
                          ],
                        ),
                      );
                    }),
                    Padding(
                      padding: const EdgeInsets.symmetric(vertical: 4),
                      child: Row(
                        children: [
                          Icon(
                            batteryUnrestricted
                                ? Icons.battery_charging_full
                                : Icons.battery_alert,
                            color: batteryUnrestricted
                                ? Colors.green
                                : Colors.orange,
                            size: 20,
                          ),
                          const SizedBox(width: 8),
                          const Expanded(child: Text('Battery (Unrestricted)')),
                          Text(
                            _isIgnoringBatteryOptimizations == null
                                ? 'Checking...'
                                : batteryUnrestricted
                                ? 'Unrestricted'
                                : 'Restricted',
                            style: TextStyle(
                              color: batteryUnrestricted
                                  ? Colors.green
                                  : Colors.orange,
                              fontWeight: FontWeight.w500,
                            ),
                          ),
                        ],
                      ),
                    ),
                    const SizedBox(height: 12),
                    if (!_allPermissionsGranted)
                      FilledButton.icon(
                        onPressed: _requestPermissions,
                        icon: const Icon(Icons.security),
                        label: const Text('Grant All Permissions'),
                      ),
                    if (!batteryUnrestricted) ...[
                      const SizedBox(height: 8),
                      OutlinedButton.icon(
                        onPressed: _requestDisableBatteryOptimization,
                        icon: const Icon(Icons.battery_saver),
                        label: const Text('Allow Unrestricted Battery'),
                      ),
                    ],
                    if (_allPermissionsGranted && batteryUnrestricted)
                      const Text(
                        '✅ Ready for reliable background operation!',
                        textAlign: TextAlign.center,
                        style: TextStyle(
                          color: Colors.green,
                          fontWeight: FontWeight.bold,
                        ),
                      ),
                  ],
                ),
              ),
            ),
            const SizedBox(height: 16),

            // 3. GPS Test Card
            Card(
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      children: [
                        const Icon(Icons.satellite_alt, color: Colors.blue),
                        const SizedBox(width: 8),
                        Text(
                          'GPS Test',
                          style: Theme.of(context).textTheme.titleMedium,
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    FilledButton.icon(
                      onPressed: _isFetchingLocation ? null : _testGps,
                      icon: _isFetchingLocation
                          ? const SizedBox(
                              width: 18,
                              height: 18,
                              child: CircularProgressIndicator(
                                strokeWidth: 2,
                                color: Colors.white,
                              ),
                            )
                          : const Icon(Icons.my_location),
                      label: Text(
                        _isFetchingLocation
                            ? 'Fetching GPS...'
                            : 'Test GPS Location',
                      ),
                    ),
                    if (_lastLocation != null) ...[
                      const SizedBox(height: 12),
                      Container(
                        padding: const EdgeInsets.all(12),
                        decoration: BoxDecoration(
                          color: Colors.grey.shade100,
                          borderRadius: BorderRadius.circular(8),
                        ),
                        child: SelectableText(
                          _lastLocation!,
                          style: const TextStyle(fontFamily: 'monospace'),
                        ),
                      ),
                    ],
                  ],
                ),
              ),
            ),
            const SizedBox(height: 16),

            // 4. SMS Activity Log Card
            Card(
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      children: [
                        const Icon(Icons.sms, color: Colors.deepPurple),
                        const SizedBox(width: 8),
                        Text(
                          'SMS Activity',
                          style: Theme.of(context).textTheme.titleMedium,
                        ),
                        const Spacer(),
                        IconButton(
                          icon: const Icon(Icons.refresh, size: 20),
                          onPressed: _loadLastSmsEvent,
                          tooltip: 'Refresh',
                        ),
                      ],
                    ),
                    const SizedBox(height: 8),
                    if (_lastSmsSender == null)
                      const Text(
                        'No SMS requests received yet.\n'
                        'Send your secret command from your iPhone to test!',
                        style: TextStyle(color: Colors.grey),
                      )
                    else
                      Container(
                        padding: const EdgeInsets.all(12),
                        decoration: BoxDecoration(
                          color: Colors.deepPurple.shade50,
                          borderRadius: BorderRadius.circular(8),
                        ),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text('📱 From: $_lastSmsSender'),
                            Text('🕐 Time: $_lastSmsTime'),
                            const SizedBox(height: 4),
                            Text(
                              '📋 $_lastSmsStatus',
                              style: const TextStyle(
                                fontWeight: FontWeight.w500,
                              ),
                            ),
                          ],
                        ),
                      ),
                  ],
                ),
              ),
            ),
            const SizedBox(height: 16),

            // 5. Security Settings Card
            Card(
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Text(
                      'Security Settings',
                      style: Theme.of(context).textTheme.titleMedium,
                    ),
                    const SizedBox(height: 12),
                    TextField(
                      controller: _phoneController,
                      keyboardType: TextInputType.phone,
                      decoration: const InputDecoration(
                        labelText: 'Authorized iPhone Number',
                        hintText: 'e.g. +9779800000000',
                        prefixIcon: Icon(Icons.phone),
                        border: OutlineInputBorder(),
                      ),
                    ),
                    const SizedBox(height: 12),
                    TextField(
                      controller: _commandController,
                      decoration: const InputDecoration(
                        labelText: 'Secret SMS Command',
                        hintText: 'e.g. FIND 4829',
                        prefixIcon: Icon(Icons.lock),
                        border: OutlineInputBorder(),
                      ),
                    ),
                    const SizedBox(height: 16),
                    FilledButton.icon(
                      onPressed: _saveSettings,
                      icon: const Icon(Icons.save),
                      label: const Text('Save Settings'),
                    ),
                  ],
                ),
              ),
            ),
            const SizedBox(height: 16),

            // 6. Status Card
            Card(
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Row(
                  children: [
                    const Icon(Icons.info_outline),
                    const SizedBox(width: 12),
                    Expanded(
                      child: Text(
                        _statusMessage,
                        style: Theme.of(context).textTheme.bodyMedium,
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
