// RNViewShotCaptureScreenTests.mm
//
// An alert opens its own window above the app and becomes the key window
// (#794). captureScreen must draw every visible window, lowest first, not
// only the key window.
//
// These tests show two windows of their own: a red one over the app, and a
// full screen "alert" window above it that is clear except for a blue top
// half. The alert window is the key window, as RCTAlertController makes it.

#import <XCTest/XCTest.h>
#import <UIKit/UIKit.h>
#import "RNViewShot.h"

@interface RNViewShot (CaptureScreenTestingOnly)
- (void)captureScreen:(NSDictionary *)options
              resolve:(RCTPromiseResolveBlock)resolve
               reject:(RCTPromiseRejectBlock)reject;
@end

typedef void (^RNViewShotScreenTestUIBlock)(id uiManager, NSDictionary<NSNumber *, UIView *> *viewRegistry);

// captureScreen sends `bridge.uiManager` and `addUIBlock:`.
@interface RNViewShotScreenTestUIManager : NSObject
@end

@implementation RNViewShotScreenTestUIManager
- (void)addUIBlock:(RNViewShotScreenTestUIBlock)block
{
  block(nil, @{});
}
@end

@interface RNViewShotScreenTestBridge : NSObject
@property (nonatomic, strong) RNViewShotScreenTestUIManager *uiManager;
@end

@implementation RNViewShotScreenTestBridge
@end

@interface RNViewShotCaptureScreenTests : XCTestCase
@property (nonatomic, strong) RNViewShot *module;
// RNViewShot holds its bridge weakly.
@property (nonatomic, strong) RNViewShotScreenTestBridge *bridge;
@property (nonatomic, strong) UIWindow *previousKeyWindow;
@property (nonatomic, strong) UIWindow *appWindow;
@property (nonatomic, strong) UIWindow *alertWindow;
@end

@implementation RNViewShotCaptureScreenTests

- (void)setUp
{
  [super setUp];
  self.bridge = [RNViewShotScreenTestBridge new];
  self.bridge.uiManager = [RNViewShotScreenTestUIManager new];
  self.module = [RNViewShot new];
  [self.module setValue:self.bridge forKey:@"bridge"];

  UIWindowScene *scene = nil;
  for (UIScene *candidate in UIApplication.sharedApplication.connectedScenes) {
    if ([candidate isKindOfClass:[UIWindowScene class]]) {
      scene = (UIWindowScene *)candidate;
      break;
    }
  }
  XCTAssertNotNil(scene, @"the test host has no window scene");
  self.previousKeyWindow = scene.keyWindow;

  self.appWindow = [[UIWindow alloc] initWithWindowScene:scene];
  self.appWindow.windowLevel = UIWindowLevelNormal + 1;
  self.appWindow.backgroundColor = UIColor.redColor;
  self.appWindow.hidden = NO;

  self.alertWindow = [[UIWindow alloc] initWithWindowScene:scene];
  self.alertWindow.windowLevel = UIWindowLevelAlert + 1;
  self.alertWindow.backgroundColor = UIColor.clearColor;
  CGSize size = self.alertWindow.bounds.size;
  UIView *alert = [[UIView alloc] initWithFrame:CGRectMake(0, 0, size.width, size.height / 2)];
  alert.backgroundColor = UIColor.blueColor;
  [self.alertWindow addSubview:alert];
  [self.alertWindow makeKeyAndVisible];
}

- (void)tearDown
{
  self.alertWindow.hidden = YES;
  self.appWindow.hidden = YES;
  self.alertWindow = nil;
  self.appWindow = nil;
  [self.previousKeyWindow makeKeyWindow];
  [super tearDown];
}

// Lets the new windows get a size and become visible before the capture.
- (void)waitForScreenUpdate
{
  XCTestExpectation *shown = [self expectationWithDescription:@"windows on screen"];
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.5 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
    [shown fulfill];
  });
  [self waitForExpectations:@[ shown ] timeout:5];
}

- (UIImage *)captureScreen
{
  [self waitForScreenUpdate];
  return [self captureScreenNowWithOptions:@{}];
}

// Captures without waiting first, so a change made just before the call is not on screen yet.
- (UIImage *)captureScreenNowWithOptions:(NSDictionary *)extraOptions
{
  NSMutableDictionary *options = [@{ @"format" : @"png", @"quality" : @1, @"result" : @"base64" } mutableCopy];
  [options addEntriesFromDictionary:extraOptions];
  XCTestExpectation *done = [self expectationWithDescription:@"capture settles"];
  __block NSString *base64 = nil;
  __block NSString *failure = nil;
  [self.module captureScreen:options
                     resolve:^(id result) {
                       base64 = result;
                       [done fulfill];
                     }
                      reject:^(NSString *code, NSString *message, NSError *error) {
                        failure = message;
                        [done fulfill];
                      }];
  [self waitForExpectations:@[ done ] timeout:10];

  XCTAssertNil(failure, @"capture rejected: %@", failure);
  NSData *data = [[NSData alloc] initWithBase64EncodedString:base64 options:0];
  UIImage *image = data ? [UIImage imageWithData:data] : nil;
  XCTAssertNotNil(image, @"capture did not resolve to a decodable PNG");
  return image;
}

static NSString *ColorName(const uint8_t *rgba)
{
  if (rgba[3] < 32) return @"transparent";
  BOOL r = rgba[0] > 192, g = rgba[1] > 192, b = rgba[2] > 192;
  BOOL rLow = rgba[0] < 64, gLow = rgba[1] < 64, bLow = rgba[2] < 64;
  if (r && gLow && bLow) return @"red";
  if (rLow && gLow && b) return @"blue";
  if (rLow && g && bLow) return @"green";
  if (rLow && gLow && bLow) return @"black";
  return [NSString stringWithFormat:@"rgba(%d,%d,%d,%d)", rgba[0], rgba[1], rgba[2], rgba[3]];
}

// Colors at the centers of the image's four quadrants (top-left, top-right,
// bottom-left, bottom-right).
static NSArray<NSString *> *QuadrantColors(UIImage *image)
{
  CGImageRef cgImage = image.CGImage;
  size_t width = CGImageGetWidth(cgImage);
  size_t height = CGImageGetHeight(cgImage);
  CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
  CGContextRef context = CGBitmapContextCreate(NULL, width, height, 8, width * 4, space,
                                               (CGBitmapInfo)kCGImageAlphaPremultipliedLast);
  CGColorSpaceRelease(space);
  CGContextDrawImage(context, CGRectMake(0, 0, width, height), cgImage);
  const uint8_t *pixels = (const uint8_t *)CGBitmapContextGetData(context);

  NSMutableArray<NSString *> *names = [NSMutableArray array];
  const CGFloat points[4][2] = { { 0.25, 0.25 }, { 0.75, 0.25 }, { 0.25, 0.75 }, { 0.75, 0.75 } };
  for (int i = 0; i < 4; i++) {
    size_t x = (size_t)(points[i][0] * width);
    size_t y = (size_t)(points[i][1] * height);
    [names addObject:ColorName(pixels + (y * width + x) * 4)];
  }
  CGContextRelease(context);
  return names;
}

- (void)testAlertWindow_capturesTheWindowsBelowIt
{
  UIImage *image = [self captureScreen];
  // On master the capture held only the alert window: the bottom half was transparent.
  NSArray<NSString *> *expected = @[ @"blue", @"blue", @"red", @"red" ];
  XCTAssertEqualObjects(QuadrantColors(image), expected);
}

- (void)testAlertWindow_masksAreFilledUnderTheWindowsAbove
{
  CGSize size = self.appWindow.bounds.size;
  // Top left: under the blue alert, so the alert covers it.
  UIView *coveredMask = [[UIView alloc] initWithFrame:CGRectMake(0, 0, size.width / 2, size.height / 2)];
  [coveredMask setValue:@"rn-view-shot-mask:ff00ff00" forKey:@"nativeID"];
  [self.appWindow addSubview:coveredMask];
  // Bottom left: nothing above it, so it is filled.
  UIView *visibleMask = [[UIView alloc] initWithFrame:CGRectMake(0, size.height / 2, size.width / 2, size.height / 2)];
  [visibleMask setValue:@"rn-view-shot-mask:ff00ff00" forKey:@"nativeID"];
  [self.appWindow addSubview:visibleMask];

  UIImage *image = [self captureScreen];
  NSArray<NSString *> *expected = @[ @"blue", @"blue", @"green", @"red" ];
  XCTAssertEqualObjects(QuadrantColors(image), expected);
}

- (void)testAlertWindow_masksGetTheWindowAlpha
{
  CGSize size = self.alertWindow.bounds.size;
  // A black mask over the bottom left of a half transparent alert window. On screen the red
  // app shows through it, as it does through the rest of that window.
  UIView *mask = [[UIView alloc] initWithFrame:CGRectMake(0, size.height / 2, size.width / 2, size.height / 2)];
  [mask setValue:@"rn-view-shot-mask:ff000000" forKey:@"nativeID"];
  [self.alertWindow addSubview:mask];
  self.alertWindow.alpha = 0.5;

  NSArray<NSString *> *colors = QuadrantColors([self captureScreen]);
  // It was "black" when the mask was filled on the capture at full opacity.
  XCTAssertTrue([colors[2] hasPrefix:@"rgba("], @"the mask is %@", colors[2]);
  XCTAssertEqualObjects(colors[3], @"red");
}

- (void)testSmallKeyWindow_capturesItsPartOfTheScreen
{
  CGSize size = self.appWindow.bounds.size;
  // A key window over the bottom right quarter of the screen, with a green top half.
  UIWindow *small = [[UIWindow alloc] initWithWindowScene:self.appWindow.windowScene];
  small.frame = CGRectMake(size.width / 2, size.height / 2, size.width / 2, size.height / 2);
  small.windowLevel = UIWindowLevelAlert + 2;
  small.backgroundColor = UIColor.clearColor;
  UIView *top = [[UIView alloc] initWithFrame:CGRectMake(0, 0, size.width / 2, size.height / 4)];
  top.backgroundColor = UIColor.greenColor;
  [small addSubview:top];
  // A visible window with an empty frame has nothing to draw.
  UIWindow *empty = [[UIWindow alloc] initWithWindowScene:self.appWindow.windowScene];
  empty.frame = CGRectZero;
  empty.hidden = NO;
  [small makeKeyAndVisible];

  UIImage *image = [self captureScreen];
  small.hidden = YES;
  empty.hidden = YES;

  // When each window was placed at its screen position, the alert's blue half filled the capture.
  NSArray<NSString *> *expected = @[ @"green", @"green", @"red", @"red" ];
  XCTAssertEqualObjects(QuadrantColors(image), expected);
}

- (void)testCaptureScreen_includesAChangeMadeJustBeforeTheCall
{
  [self waitForScreenUpdate];
  self.appWindow.backgroundColor = UIColor.greenColor;
  UIImage *image = [self captureScreenNowWithOptions:@{}];
  // With afterScreenUpdates:NO the bottom half was still red.
  NSArray<NSString *> *expected = @[ @"blue", @"blue", @"green", @"green" ];
  XCTAssertEqualObjects(QuadrantColors(image), expected);
}

- (void)testCaptureScreen_useRenderInContextFillsMasks
{
  CGSize size = self.alertWindow.bounds.size;
  UIView *mask = [[UIView alloc] initWithFrame:CGRectMake(0, size.height / 2, size.width / 2, size.height / 2)];
  [mask setValue:@"rn-view-shot-mask:ff00ff00" forKey:@"nativeID"];
  [self.alertWindow addSubview:mask];

  [self waitForScreenUpdate];
  UIImage *image = [self captureScreenNowWithOptions:@{ @"useRenderInContext" : @YES }];
  // useRenderInContext draws only the key window, so the bottom right is empty. The mask in it
  // must still be filled: it was left transparent when captureScreen skipped the mask pass.
  NSArray<NSString *> *expected = @[ @"blue", @"blue", @"green", @"transparent" ];
  XCTAssertEqualObjects(QuadrantColors(image), expected);
}

@end
