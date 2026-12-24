// Puts the text it reads from stdin on the clipboard of the simulator it runs in (`simctl spawn <udid> <this>`).
// Exits with 0 once the clipboard took it, 1 when it did not, 2 when the text is not UTF-8.
#import <UIKit/UIKit.h>

int main(void) {
    @autoreleasepool {
        NSData *data = [NSFileHandle.fileHandleWithStandardInput readDataToEndOfFile];
        NSString *text = [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
        if (!text) return 2;
        UIPasteboard *clipboard = UIPasteboard.generalPasteboard;
        NSInteger before = clipboard.changeCount;
        clipboard.string = text;
        return clipboard.changeCount == before ? 1 : 0;
    }
}
