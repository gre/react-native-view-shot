// Workaround for wix/Detox#5004 (Detox 20.51.4): DetoxSync detects the new
// architecture by calling -[RCTAppDelegate newArchEnabled] through its raw IMP,
// with a nil receiver, from a +load. React Native 0.89 removed that selector, so
// Detox falls back to its old-architecture timer hook and crashes at launch.
// This category re-adds the selector so Detox stays on its new-architecture path.
// It must stay Objective-C and never touch self: a Swift @objc thunk reads the
// receiver's type and crashes on nil. Debug only, as the Detox build
// (ios.sim.debug) is the only one that needs it. Remove once a Detox release
// fixes #5004, or when React Native removes RCTAppDelegate.
#if DEBUG
#import <UIKit/UIKit.h>

// Declared here rather than importing RCTAppDelegate.h, which pulls in React's
// C++ headers. Only the class name matters: the category attaches to the
// RCTAppDelegate class that React links into the app. Do not import React
// headers in this file: they redeclare the class with its real superclass.
@interface RCTAppDelegate : UIResponder
@end

@interface RCTAppDelegate (RNViewShotDetoxNewArch)
- (BOOL)newArchEnabled;
@end

@implementation RCTAppDelegate (RNViewShotDetoxNewArch)
- (BOOL)newArchEnabled
{
  return YES;
}
@end
#endif
