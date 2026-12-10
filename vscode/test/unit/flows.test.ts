import { describe, expect, it } from 'vitest';
import { isFlowPath, recordingText, runResultText } from '../../src/testing/flows';

describe('Maestro flows', () => {
  it('lists only YAML files in a .maestro folder', () => {
    expect(isFlowPath('/app/.maestro/check.yaml')).toBe(true);
    expect(isFlowPath('/app/.maestro/check.YML')).toBe(true);
    expect(isFlowPath('/app/.maestro/sub/check.yaml')).toBe(false);
    expect(isFlowPath('/app/maestro/check.yaml')).toBe(false);
    expect(isFlowPath('/app/.maestro/notes.md')).toBe(false);
  });

  it('reports a pass with its steps, and a failure with the step that failed', () => {
    expect(runResultText('check.yaml', { passed: true, log: ['1. tapOn: ok', '2. tapOn: ok'] })).toBe('check.yaml passed (2 steps)');
    expect(runResultText('check.yaml', { passed: true, log: ['1. back: ok'] })).toBe('check.yaml passed (1 step)');
    expect(runResultText('check.yaml', { passed: false, log: ['1. tapOn: ok', '2. tapOn "Go": not found (Go)'] }))
      .toBe('check.yaml failed: 2. tapOn "Go": not found (Go)');
    expect(runResultText('check.yaml', { passed: false, log: [], error: 'No device is running. Select one first.' }))
      .toBe('check.yaml did not run: No device is running. Select one first.');
  });

  it('counts the recorded steps in the status bar', () => {
    expect(recordingText(0)).toBe('$(circle-filled) Test · 0 steps');
    expect(recordingText(1)).toBe('$(circle-filled) Test · 1 step');
  });
});
