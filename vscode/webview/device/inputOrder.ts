// Keys and shortcuts go to the daemon through the extension, touches straight to its frame socket: a touch could
// overtake the shortcut before it (⌘V, then a tap on another field). So touches wait for the keys and shortcuts sent
// before them. That holds nothing up: on the device each one waits for the one before it anyway.
export class InputOrder {
  private waiting = 0;
  private held: (() => void)[] = [];

  /** A key or a shortcut, with the answer to it. */
  sent(answer: Promise<unknown>): void {
    this.waiting++;
    const done = () => {
      if (--this.waiting === 0) for (const send of this.held.splice(0)) send();
    };
    answer.then(done, done);
  }

  /** Sends a touch now, or once all of the keys and shortcuts are answered. */
  touch(send: () => void): void {
    if (this.waiting) this.held.push(send);
    else send();
  }
}
