import 'package:flutter_test/flutter_test.dart';
import 'package:phone_locator/main.dart';

void main() {
  testWidgets('Phone Locator UI renders initial controls', (
    WidgetTester tester,
  ) async {
    await tester.pumpWidget(const PhoneLocatorApp());

    expect(find.text('Personal Phone Locator'), findsOneWidget);
    expect(find.text('Locator Disabled'), findsOneWidget);
    expect(find.text('Authorized iPhone Number'), findsOneWidget);
    expect(find.text('Secret SMS Command'), findsOneWidget);
    expect(find.text('Save Settings'), findsOneWidget);
  });
}
