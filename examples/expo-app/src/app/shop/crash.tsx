// Throws while rendering, for the Crashes tab: the stack points back to this file.
import { ErrorBoundary as RouterErrorBoundary, type ErrorBoundaryProps } from 'expo-router';
import { Text } from 'react-native';

type Receipt = { lines: { title: string }[] } | undefined;

function ReceiptView({ receipt }: { receipt: Receipt }) {
  // Bug on purpose: no receipt yet.
  return <Text>{receipt!.lines.length} lines</Text>;
}

export default function CrashScreen() {
  return <ReceiptView receipt={undefined} />;
}

export function ErrorBoundary(props: ErrorBoundaryProps) {
  return <RouterErrorBoundary {...props} />;
}
