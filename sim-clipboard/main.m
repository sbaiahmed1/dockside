// Puts the text it reads from stdin on the clipboard of the simulator it runs in (`simctl spawn <udid> <this>`).
// Exits with 0 once something new is on the clipboard, 1 when nothing is, 2 when the text is not UTF-8. Whether it is
// the text is for the caller to check with `simctl pbpaste`: iOS gives this program no text back, not even its own.
#import <UIKit/UIKit.h>

int main(void) {
    @autoreleasepool {
        NSData *data = [NSFileHandle.fileHandleWithStandardInput readDataToEndOfFile];
        NSString *text = [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
        if (!text) return 2;
        UIPasteboard *clipboard = UIPasteboard.generalPasteboard;
        NSInteger before = clipboard.changeCount;
        clipboard.string = text;
        // Also waits for the clipboard: a program that ends right after writing copies nothing.
        return clipboard.changeCount == before ? 1 : 0;
    }
}
