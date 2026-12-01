// A list with a slow row: every keystroke re-renders 300 rows that each take ~1 ms. The Performance
// tab shows the dropped frames, and Re-renders draws them.
import { useState } from 'react';
import { ScrollView, Text, TextInput } from 'react-native';

import { useTheme } from '@/hooks/use-theme';

// Impure on purpose: it burns time while rendering.
/* eslint-disable react-hooks/purity */
function SlowRow({ index, filter }: { index: number; filter: string }) {
  const end = Date.now() + 1;
  while (Date.now() < end) {
    // Work that should be memoised.
  }
  const theme = useTheme();
  /* eslint-enable react-hooks/purity */
  return <Text style={{ color: theme.text, paddingVertical: 6 }}>Row {index} {filter}</Text>;
}

export default function SlowScreen() {
  'use no memo';
  const theme = useTheme();
  const [filter, setFilter] = useState('');
  return (
    <ScrollView style={{ backgroundColor: theme.background }} contentContainerStyle={{ padding: 16 }}>
      <TextInput
        placeholder="Type here and watch the frame rate"
        placeholderTextColor={theme.textSecondary}
        value={filter}
        onChangeText={setFilter}
        style={{ height: 44, borderRadius: 12, paddingHorizontal: 12, backgroundColor: theme.backgroundElement, color: theme.text, marginBottom: 12 }}
      />
      {Array.from({ length: 300 }, (_, i) => (
        <SlowRow key={i} index={i} filter={filter} />
      ))}
    </ScrollView>
  );
}
