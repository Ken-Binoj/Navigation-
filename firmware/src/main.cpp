#include <Arduino.h>
#include <NimBLEDevice.h>
#include <Wire.h>
#include <math.h>
#include <stdlib.h>

#include "display_config.h"

#define LEAN_DIR_SIGN 1.0f

namespace {

constexpr char kDeviceName[] = "ESP32-Nav";
constexpr char kServiceUuid[] = "12345678-1234-1234-1234-1234567890ab";
constexpr char kRouteCharacteristicUuid[] =
    "12345678-1234-1234-1234-1234567890ac";
constexpr size_t kMaxPayloadBytes = 380;
constexpr size_t kMaxRoutePoints = 25;
constexpr size_t kMaxSideRoadStubs = 6;
constexpr uint8_t kImuAddressLow = 0x6A;
constexpr uint8_t kImuAddressHigh = 0x6B;
constexpr uint8_t kImuWhoAmIRegister = 0x00;
constexpr uint8_t kImuControl1Register = 0x02;
constexpr uint8_t kImuAccelControlRegister = 0x03;
constexpr uint8_t kImuGyroControlRegister = 0x04;
constexpr uint8_t kImuSensorEnableRegister = 0x08;
constexpr uint8_t kImuAccelDataRegister = 0x35;
constexpr float kImuAccelScaleLsbPerG = 8192.0f;
constexpr float kImuGyroScaleLsbPerDps = 64.0f;
constexpr uint32_t kReadyFrameIntervalMs = 40;
constexpr uint32_t kMinDrawIntervalMs = 33;
constexpr uint32_t kStaleNavTimeoutMs = 8000;
constexpr uint32_t kReadyArrowRiseDurationMs = 1600;
constexpr uint32_t kSlightTurnFlashDurationMs = 1500;
constexpr uint32_t kSlightTurnFlashIntervalMs = 100;
constexpr uint8_t kTouchAddress = 0x15;
constexpr uint8_t kTouchSdaPin = 6;
constexpr uint8_t kTouchSclPin = 7;
constexpr uint8_t kTouchResetPin = 13;
constexpr uint8_t kTouchInterruptPin = 5;
constexpr uint32_t kTouchPollIntervalMs = 10;
constexpr uint32_t kShadeIdleTimeoutMs = 5000;
constexpr uint32_t kTouchDebounceMs = 300;
constexpr uint32_t kShadeOpenGuardMs = 400;
constexpr uint32_t kMaximumTapDurationMs = 500;
constexpr size_t kMaxSmoothedRoutePoints =
    2 + (kMaxRoutePoints - 2) * 9;

struct RoutePoint {
  int x;
  int y;
};

struct SmoothedRoutePoint {
  float x;
  float y;
};

struct RouteSideRoadStub {
  int x;
  int y;
  int angle;
};

struct RouteData {
  char arrow[3];
  char distance[kMaxPayloadBytes + 1];
  char label[kMaxPayloadBytes + 1];
  RoutePoint points[kMaxRoutePoints];
  size_t pointCount;
  RouteSideRoadStub sideRoadStubs[kMaxSideRoadStubs];
  size_t sideRoadStubCount;
  char remainingDistance[32];
  char eta[24];
  uint8_t progressPct;
  bool hasMeta;
  bool rainLockEnabled;
  bool progressRingEnabled;
  bool rerouting;
};

enum DisplayMode {
  MODE_IDLE,
  MODE_LEAN_ANGLE,
  MODE_NAVIGATION
};

LGFX display;
LGFX_Sprite frame(&display);
RouteData route = {};
char rxBuffer[kMaxPayloadBytes + 1] = {};
size_t rxLength = 0;
volatile uint32_t rxPacketSeq = 0;
DisplayMode displayMode = MODE_IDLE;
bool imuAvailable = false;
bool accelFilterInitialized = false;
uint8_t imuAddress = kImuAddressLow;
float filteredAccelX = 0.0f;
float filteredAccelY = 0.0f;
float fusedLeanDegrees = 0.0f;
float leanAngleDegrees = 0.0f;
float peakLeftLeanDegrees = 0.0f;
float peakRightLeanDegrees = 0.0f;
float gzBias = 0.0f;
float leanZeroOffset = 0.0f;
float latestAccelLeanDegrees = 0.0f;
float latestScreenAy = 0.0f;
uint8_t leanCalibrationSamples = 0;
uint8_t leanZeroCalibrationSamples = 0;
float dotAngle = 1.570796327f;
float dotVelocity = 0.0f;
uint32_t startupStartedAtMs = 0;
uint32_t lastReadyFrameAtMs = 0;
uint32_t lastImuMs = 0;
uint32_t lastDrawMs = 0;
uint32_t frameRequestSeq = 0;
uint32_t flashUntilMs = 0;
uint32_t lastFlashToggleAtMs = 0;
bool flashBorderOn = false;
bool flashedOnAppear = false;
bool flashedAt100m = false;
char currentPlaceName[kMaxPayloadBytes + 1] = {};
uint32_t placeBannerVisibleUntilMs = 0;
uint32_t infoOverlayVisibleUntilMs = 0;
uint32_t etaPanelVisibleUntilMs = 0;
bool touchIsDown = false;
volatile bool touchIrq = false;
bool touchStartedInShade = false;
bool touchStartedInEtaPanel = false;
bool swipeConsumed = false;
bool rainLockEnabled = false;
bool progressRingEnabled = false;
volatile bool bleConnected = false;
uint32_t lastNavPacketMs = 0;
uint32_t lastDynamicFrameAtMs = 0;
bool lastRenderedBleConnected = false;
bool lastRenderedStaleState = false;
int startX = 0;
int startY = 0;
int lastX = 0;
int lastY = 0;
uint8_t validSampleCount = 0;
bool shadeOpen = false;
uint8_t shadeBrightnessPercent = 100;
uint32_t lastPlaceTapAtMs = 0;
uint32_t shadeOpenedAtMs = 0;
uint32_t shadeVisibleUntilMs = 0;
uint32_t lastTouchPollMs = 0;
uint32_t touchStartedAtMs = 0;
portMUX_TYPE payloadMux = portMUX_INITIALIZER_UNLOCKED;

void IRAM_ATTR onTouchISR() {
  touchIrq = true;
}

bool isActiveNavigation() {
  return displayMode == MODE_NAVIGATION && route.arrow[0] != 'F';
}

bool parseNumber(const char*& cursor, int maximum, int& value) {
  if (*cursor < '0' || *cursor > '9') {
    return false;
  }

  value = 0;
  while (*cursor >= '0' && *cursor <= '9') {
    const int digit = *cursor - '0';
    if (value > maximum / 10 ||
        (value == maximum / 10 && digit > maximum % 10)) {
      return false;
    }
    value = value * 10 + digit;
    ++cursor;
  }
  return true;
}

bool isManeuver(const char* value, size_t length) {
  if (length == 1) {
    return value[0] == 'S' || value[0] == 'L' || value[0] == 'R' ||
           value[0] == 'U' || value[0] == 'F';
  }
  return length == 2 &&
         ((value[0] == 'O' && value[1] >= '1' && value[1] <= '6') ||
          (value[0] == 'S' && (value[1] == 'L' || value[1] == 'R')));
}

size_t utf8CharacterLength(uint8_t firstByte) {
  if ((firstByte & 0x80) == 0) return 1;
  if ((firstByte & 0xE0) == 0xC0) return 2;
  if ((firstByte & 0xF0) == 0xE0) return 3;
  if ((firstByte & 0xF8) == 0xF0) return 4;
  return 1;
}

void copySanitizedLabel(const char* source, char* destination,
                        size_t destinationSize) {
  size_t outputLength = 0;
  size_t characterCount = 0;
  while (*source != '\0' && characterCount < 24 &&
         outputLength + 1 < destinationSize) {
    const uint8_t firstByte = static_cast<uint8_t>(*source);
    if (firstByte == '|' || firstByte == ';') {
      ++source;
      continue;
    }

    const size_t characterLength = utf8CharacterLength(firstByte);
    bool completeCharacter = true;
    for (size_t byte = 0; byte < characterLength; ++byte) {
      if (source[byte] == '\0') {
        completeCharacter = false;
        break;
      }
    }
    if (!completeCharacter || outputLength + characterLength >= destinationSize) {
      break;
    }
    memcpy(destination + outputLength, source, characterLength);
    outputLength += characterLength;
    source += characterLength;
    ++characterCount;
  }
  destination[outputLength] = '\0';
}

bool parseMeta(const char* source, size_t length, RouteData& parsed) {
  if (length == 0 || length >= kMaxPayloadBytes) return false;
  char text[kMaxPayloadBytes + 1] = {};
  memcpy(text, source, length);
  char* firstComma = strchr(text, ',');
  if (firstComma == nullptr) return false;
  *firstComma = '\0';
  char* secondComma = strchr(firstComma + 1, ',');
  if (secondComma == nullptr) return false;
  *secondComma = '\0';
  char* thirdComma = strchr(secondComma + 1, ',');
  if (thirdComma == nullptr) return false;
  *thirdComma = '\0';

  const char* progressCursor = text;
  int progress = 0;
  if (!parseNumber(progressCursor, 100, progress) ||
      progressCursor == text || *progressCursor != '\0') {
    return false;
  }
  const size_t remainingLength =
      static_cast<size_t>(secondComma - (firstComma + 1));
  const size_t etaLength =
      static_cast<size_t>(thirdComma - (secondComma + 1));
  const char* flags = thirdComma + 1;
  if (remainingLength == 0 || remainingLength >= sizeof(parsed.remainingDistance) ||
      etaLength == 0 || etaLength >= sizeof(parsed.eta) ||
      strlen(flags) != 6 || flags[0] != 'R' ||
      (flags[1] != '0' && flags[1] != '1') || flags[2] != 'P' ||
      (flags[3] != '0' && flags[3] != '1') || flags[4] != 'A' ||
      (flags[5] != '0' && flags[5] != '1')) {
    return false;
  }

  memcpy(parsed.remainingDistance, firstComma + 1, remainingLength);
  parsed.remainingDistance[remainingLength] = '\0';
  memcpy(parsed.eta, secondComma + 1, etaLength);
  parsed.eta[etaLength] = '\0';
  parsed.progressPct = static_cast<uint8_t>(progress);
  parsed.hasMeta = true;
  parsed.rainLockEnabled = flags[1] == '1';
  parsed.progressRingEnabled = flags[3] == '1';
  parsed.rerouting = flags[5] == '1';
  return true;
}

bool parsePacket(const char* packet, size_t length, RouteData& parsed) {
  if (length == 0 || length > kMaxPayloadBytes) {
    return false;
  }

  char text[kMaxPayloadBytes + 1];
  memcpy(text, packet, length);
  text[length] = '\0';

  char* firstSeparator = strchr(text, '|');
  if (firstSeparator == nullptr) {
    return false;
  }
  const size_t maneuverLength = static_cast<size_t>(firstSeparator - text);
  if (!isManeuver(text, maneuverLength)) {
    return false;
  }

  char* secondSeparator = strchr(firstSeparator + 1, '|');
  if (secondSeparator == nullptr || secondSeparator == firstSeparator + 1) {
    return false;
  }
  char* thirdSeparator = strchr(secondSeparator + 1, '|');
  char* fourthSeparator =
      thirdSeparator == nullptr ? nullptr : strchr(thirdSeparator + 1, '|');
  char* fifthSeparator =
      fourthSeparator == nullptr ? nullptr : strchr(fourthSeparator + 1, '|');
  if (fifthSeparator != nullptr &&
      strchr(fifthSeparator + 1, '|') != nullptr) {
    return false;
  }

  const size_t distanceLength =
      static_cast<size_t>(secondSeparator - (firstSeparator + 1));
  if (distanceLength >= sizeof(parsed.distance)) {
    return false;
  }

  RouteData candidate = {};
  memcpy(candidate.arrow, text, maneuverLength);
  candidate.arrow[maneuverLength] = '\0';
  memcpy(candidate.distance, firstSeparator + 1, distanceLength);
  candidate.distance[distanceLength] = '\0';

  char* pointsEnd = thirdSeparator == nullptr ? text + length : thirdSeparator;
  if (thirdSeparator != nullptr) {
    char* labelEnd = fourthSeparator == nullptr ? text + length : fourthSeparator;
    const size_t labelLength = static_cast<size_t>(labelEnd - (thirdSeparator + 1));
    if (labelLength >= sizeof(candidate.label)) return false;
    memcpy(candidate.label, thirdSeparator + 1, labelLength);
    candidate.label[labelLength] = '\0';
    char sanitizedLabel[kMaxPayloadBytes + 1] = {};
    copySanitizedLabel(candidate.label, sanitizedLabel, sizeof(sanitizedLabel));
    strlcpy(candidate.label, sanitizedLabel, sizeof(candidate.label));
  }
  const char* cursor = secondSeparator + 1;
  while (cursor < pointsEnd && *cursor != '\0') {
    if (candidate.pointCount >= kMaxRoutePoints) {
      return false;
    }

    RoutePoint& point = candidate.points[candidate.pointCount];
    if (!parseNumber(cursor, 240, point.x) || *cursor != ',') {
      return false;
    }
    ++cursor;
    if (!parseNumber(cursor, 240, point.y)) {
      return false;
    }
    ++candidate.pointCount;

    if (cursor >= pointsEnd || *cursor == '\0') {
      break;
    }
    if (*cursor != ';') {
      return false;
    }
    ++cursor;
    if (*cursor == '\0') {
      return false;
    }
  }

  if (fourthSeparator != nullptr) {
    cursor = fourthSeparator + 1;
    const char* stubsEnd =
        fifthSeparator == nullptr ? text + length : fifthSeparator;
    while (cursor < stubsEnd && *cursor != '\0') {
      if (candidate.sideRoadStubCount >= kMaxSideRoadStubs) return false;
      RouteSideRoadStub& stub =
          candidate.sideRoadStubs[candidate.sideRoadStubCount];
      if (!parseNumber(cursor, 240, stub.x) || *cursor != ',') return false;
      ++cursor;
      if (!parseNumber(cursor, 240, stub.y) || *cursor != ',') return false;
      ++cursor;
      if (!parseNumber(cursor, 359, stub.angle)) return false;
      ++candidate.sideRoadStubCount;
      if (cursor >= stubsEnd || *cursor == '\0') break;
      if (*cursor != ';') return false;
      ++cursor;
      if (cursor >= stubsEnd || *cursor == '\0') return false;
    }
  }

  if (fifthSeparator != nullptr &&
      !parseMeta(fifthSeparator + 1,
                 static_cast<size_t>(text + length - (fifthSeparator + 1)),
                 candidate)) {
    return false;
  }

  const bool isArrival = candidate.arrow[0] == 'F';
  if ((isArrival && candidate.pointCount != 0) ||
      (!isArrival && candidate.pointCount == 0)) {
    return false;
  }
  parsed = candidate;
  return true;
}

bool isSlightTurn(const char* arrow) {
  return strcmp(arrow, "SL") == 0 || strcmp(arrow, "SR") == 0;
}

float parseDistanceMeters(const char* distance) {
  char* unit = nullptr;
  const float value = strtof(distance, &unit);
  if (unit == distance || value <= 0.0f) return 0.0f;
  while (*unit == ' ' || *unit == '\t') ++unit;
  if (strncmp(unit, "km", 2) == 0) return value * 1000.0f;
  if (*unit == 'm') return value;
  return 0.0f;
}

void startSlightTurnFlash(uint32_t now) {
  flashUntilMs = now + kSlightTurnFlashDurationMs;
  lastFlashToggleAtMs = now;
  flashBorderOn = true;
}

void updateSlightTurnFlash(const RouteData& nextRoute, uint32_t now) {
  const bool arrowChanged = strcmp(route.arrow, nextRoute.arrow) != 0;
  const bool nextIsSlightTurn = isSlightTurn(nextRoute.arrow);
  if (arrowChanged) {
    flashedOnAppear = false;
    flashedAt100m = false;
  }

  if (nextIsSlightTurn && arrowChanged && !flashedOnAppear) {
    startSlightTurnFlash(now);
    flashedOnAppear = true;
  }

  if (nextIsSlightTurn && !flashedAt100m) {
    const float distanceMeters = parseDistanceMeters(nextRoute.distance);
    if (distanceMeters > 0.0f && distanceMeters <= 100.0f) {
      startSlightTurnFlash(now);
      flashedAt100m = true;
    }
  }
}

void drawSegment(int x0, int y0, int x1, int y1, uint16_t color) {
  frame.drawWideLine(x0, y0, x1, y1, 2.5f, color);
  frame.fillCircle(x0, y0, 3, color);
  frame.fillCircle(x1, y1, 3, color);
}

bool appendSmoothedRoutePoint(SmoothedRoutePoint* points, size_t& count,
                              float x, float y) {
  if (count >= kMaxSmoothedRoutePoints) {
    return false;
  }
  points[count++] = {x, y};
  return true;
}

float routeDistance(const RoutePoint& first, const RoutePoint& second);

void drawIconQuadraticSegment(float startX, float startY, float controlX,
                              float controlY, float endX, float endY,
                              uint16_t color) {
  constexpr int kCurveSubsteps = 8;
  float previousX = startX;
  float previousY = startY;
  for (int step = 1; step <= kCurveSubsteps; ++step) {
    const float t = static_cast<float>(step) / kCurveSubsteps;
    const float inverseT = 1.0f - t;
    const float x = inverseT * inverseT * startX +
                    2.0f * inverseT * t * controlX + t * t * endX;
    const float y = inverseT * inverseT * startY +
                    2.0f * inverseT * t * controlY + t * t * endY;
    drawSegment(static_cast<int>(lroundf(previousX)),
                static_cast<int>(lroundf(previousY)),
                static_cast<int>(lroundf(x)), static_cast<int>(lroundf(y)),
                color);
    previousX = x;
    previousY = y;
  }
}

void drawSmoothedRouteSegment(const SmoothedRoutePoint& start,
                              const SmoothedRoutePoint& end, uint16_t color,
                              float radius, int jointRadius) {
  frame.drawWideLine(start.x, start.y, end.x, end.y, radius, color);
  frame.fillCircle(static_cast<int>(lroundf(start.x)),
                   static_cast<int>(lroundf(start.y)), jointRadius, color);
  frame.fillCircle(static_cast<int>(lroundf(end.x)),
                   static_cast<int>(lroundf(end.y)), jointRadius, color);
}

void drawSideRoadStubs() {
  for (size_t stubIndex = 0; stubIndex < route.sideRoadStubCount; ++stubIndex) {
    const RouteSideRoadStub& stub = route.sideRoadStubs[stubIndex];
    const float radians = stub.angle * 3.14159265358979323846f / 180.0f;
    const float dx = sinf(radians);
    const float dy = -cosf(radians);
    float previousX = static_cast<float>(stub.x);
    float previousY = static_cast<float>(stub.y);
    for (int segment = 0; segment < 6; ++segment) {
      const float startFraction = segment / 5.0f;
      const float endFraction = (segment + 1) / 6.0f;
      const float endX = stub.x + dx * 53.0f * endFraction;
      const float endY = stub.y + dy * 53.0f * endFraction;
      const float red = 110.0f + (15.0f - 110.0f) * startFraction;
      const float green = 115.0f + (16.0f - 115.0f) * startFraction;
      const float blue = 125.0f + (18.0f - 125.0f) * startFraction;
      const uint16_t color = frame.color565(
          static_cast<uint8_t>(lroundf(red)),
          static_cast<uint8_t>(lroundf(green)),
          static_cast<uint8_t>(lroundf(blue)));
      frame.drawWideLine(previousX, previousY, endX, endY, 2.5f, color);
      previousX = endX;
      previousY = endY;
    }
  }
}

void drawSmoothRoute() {
  if (route.pointCount < 2) {
    return;
  }

  SmoothedRoutePoint points[kMaxSmoothedRoutePoints];
  size_t pointCount = 0;
  if (!appendSmoothedRoutePoint(points, pointCount, route.points[0].x,
                                route.points[0].y)) {
    return;
  }
  for (size_t i = 1; i + 1 < route.pointCount; ++i) {
    const RoutePoint& previous = route.points[i - 1];
    const RoutePoint& vertex = route.points[i];
    const RoutePoint& next = route.points[i + 1];
    const float previousDistance = routeDistance(previous, vertex);
    const float nextDistance = routeDistance(vertex, next);
    const float radius = fminf(
        fminf(0.28f * previousDistance, 0.28f * nextDistance), 14.0f);
    if (radius <= 0.0f) {
      if (!appendSmoothedRoutePoint(points, pointCount, vertex.x, vertex.y)) {
        return;
      }
      continue;
    }

    const float beforeX =
        vertex.x + (previous.x - vertex.x) * radius / previousDistance;
    const float beforeY =
        vertex.y + (previous.y - vertex.y) * radius / previousDistance;
    const float afterX = vertex.x + (next.x - vertex.x) * radius / nextDistance;
    const float afterY = vertex.y + (next.y - vertex.y) * radius / nextDistance;
    if (!appendSmoothedRoutePoint(points, pointCount, beforeX, beforeY)) {
      return;
    }
    constexpr int kCurveSubsteps = 8;
    for (int step = 1; step <= kCurveSubsteps; ++step) {
      const float t = static_cast<float>(step) / kCurveSubsteps;
      const float inverseT = 1.0f - t;
      const float x = inverseT * inverseT * beforeX +
                      2.0f * inverseT * t * vertex.x + t * t * afterX;
      const float y = inverseT * inverseT * beforeY +
                      2.0f * inverseT * t * vertex.y + t * t * afterY;
      if (!appendSmoothedRoutePoint(points, pointCount, x, y)) return;
    }
  }

  const RoutePoint& last = route.points[route.pointCount - 1];
  if (!appendSmoothedRoutePoint(points, pointCount, last.x, last.y)) return;

  const uint16_t glow = frame.color565(0, 90, 110);
  for (size_t i = 1; i < pointCount; ++i) {
    drawSmoothedRouteSegment(points[i - 1], points[i], glow, 5.0f, 5);
  }

  const uint16_t core = frame.color565(0, 240, 255);
  for (size_t i = 1; i < pointCount; ++i) {
    drawSmoothedRouteSegment(points[i - 1], points[i], core, 3.0f, 3);
  }
}

float routeDistance(const RoutePoint& first, const RoutePoint& second) {
  const float dx = static_cast<float>(second.x - first.x);
  const float dy = static_cast<float>(second.y - first.y);
  return sqrtf(dx * dx + dy * dy);
}

void drawIconTriangle(int x1, int y1, int x2, int y2, int x3, int y3,
                      uint16_t color) {
  frame.fillTriangle(x1, y1, x2, y2, x3, y3, color);
}

void drawRoundabout(int exitNumber) {
  constexpr uint16_t white = 0xFFFF;
  constexpr float centerX = 120.0f;
  constexpr float centerY = 33.0f;
  constexpr float radius = 13.0f;
  constexpr float pi = 3.14159265358979323846f;
  constexpr int arcSteps = 6;
  constexpr float startDegrees = 220.0f;
  constexpr float endDegrees = 340.0f;

  frame.drawCircle(120, 33, 15, white);
  frame.drawCircle(120, 33, 14, white);
  float previousX = centerX + radius * cosf(startDegrees * pi / 180.0f);
  float previousY = centerY + radius * sinf(startDegrees * pi / 180.0f);
  for (int step = 1; step <= arcSteps; ++step) {
    const float degrees =
        startDegrees + (endDegrees - startDegrees) * step / arcSteps;
    const float radians = degrees * pi / 180.0f;
    const float x = centerX + radius * cosf(radians);
    const float y = centerY + radius * sinf(radians);
    frame.drawWideLine(static_cast<int>(lroundf(previousX)),
                       static_cast<int>(lroundf(previousY)),
                       static_cast<int>(lroundf(x)),
                       static_cast<int>(lroundf(y)), 2.0f, white);
    previousX = x;
    previousY = y;
  }

  const float endRadians = endDegrees * pi / 180.0f;
  const float tipX = centerX + radius * cosf(endRadians);
  const float tipY = centerY + radius * sinf(endRadians);
  const float tangentX = -sinf(endRadians);
  const float tangentY = cosf(endRadians);
  const float baseX = tipX - tangentX * 4.0f;
  const float baseY = tipY - tangentY * 4.0f;
  const float normalX = cosf(endRadians) * 2.5f;
  const float normalY = sinf(endRadians) * 2.5f;
  drawIconTriangle(
      static_cast<int>(lroundf(tipX)), static_cast<int>(lroundf(tipY)),
      static_cast<int>(lroundf(baseX + normalX)),
      static_cast<int>(lroundf(baseY + normalY)),
      static_cast<int>(lroundf(baseX - normalX)),
      static_cast<int>(lroundf(baseY - normalY)), white);
  frame.drawWideLine(120, 48, 120, 54, 3.0f, white);

  char exitText[] = {static_cast<char>('0' + exitNumber), '\0'};
  frame.setTextSize(2);
  frame.setTextColor(white, 0x0000);
  frame.drawString(exitText, 120 - frame.textWidth(exitText) / 2, 25);
}

void drawArrow(const char* maneuver) {
  if (maneuver[0] == 'O' && maneuver[1] >= '1' && maneuver[1] <= '6') {
    drawRoundabout(maneuver[1] - '0');
    return;
  }

  constexpr uint16_t white = 0xFFFF;
  if (strcmp(maneuver, "SL") == 0) {
    drawSegment(120, 51, 120, 42, white);
    drawIconQuadraticSegment(120.0f, 42.0f, 120.0f, 34.0f, 114.0f, 28.0f,
                             white);
    drawSegment(114, 28, 108, 22, white);
    drawIconTriangle(100, 14, 113, 17, 103, 27, white);
    return;
  }
  if (strcmp(maneuver, "SR") == 0) {
    drawSegment(120, 51, 120, 42, white);
    drawIconQuadraticSegment(120.0f, 42.0f, 120.0f, 34.0f, 126.0f, 28.0f,
                             white);
    drawSegment(126, 28, 132, 22, white);
    drawIconTriangle(140, 14, 127, 17, 137, 27, white);
    return;
  }

  switch (maneuver[0]) {
    case 'S':
      drawSegment(120, 51, 120, 29, white);
      drawIconTriangle(110, 29, 120, 16, 130, 29, white);
      break;
    case 'L':
      drawSegment(135, 51, 135, 33, white);
      drawIconQuadraticSegment(135.0f, 33.0f, 135.0f, 22.0f, 124.0f, 22.0f,
                               white);
      drawSegment(124, 22, 114, 22, white);
      drawIconTriangle(114, 13, 100, 22, 114, 31, white);
      break;
    case 'R':
      drawSegment(105, 51, 105, 33, white);
      drawIconQuadraticSegment(105.0f, 33.0f, 105.0f, 22.0f, 116.0f, 22.0f,
                               white);
      drawSegment(116, 22, 126, 22, white);
      drawIconTriangle(126, 13, 140, 22, 126, 31, white);
      break;
    case 'U':
      drawSegment(108, 51, 108, 32, white);
      drawIconQuadraticSegment(108.0f, 32.0f, 108.0f, 20.0f, 120.0f, 20.0f,
                               white);
      drawIconQuadraticSegment(120.0f, 20.0f, 132.0f, 20.0f, 132.0f, 32.0f,
                               white);
      drawSegment(132, 32, 132, 41, white);
      drawIconTriangle(123, 41, 132, 52, 141, 41, white);
      break;
    case 'F':
      frame.fillCircle(120, 26, 11, white);
      drawIconTriangle(110, 29, 130, 29, 120, 51, white);
      frame.fillCircle(120, 26, 4, 0x0000);
      break;
  }
}

void drawNavigationArrow(int centerX, int centerY) {
  const uint16_t outline = frame.color565(15, 25, 30);
  const uint16_t green = frame.color565(0, 230, 118);
  frame.fillTriangle(centerX, centerY - 10, centerX - 9, centerY + 10,
                     centerX, centerY + 4, outline);
  frame.fillTriangle(centerX, centerY - 10, centerX, centerY + 4,
                     centerX + 9, centerY + 10, outline);
  frame.fillTriangle(centerX, centerY - 8, centerX - 7, centerY + 8,
                     centerX, centerY + 3, green);
  frame.fillTriangle(centerX, centerY - 8, centerX, centerY + 3,
                     centerX + 7, centerY + 8, green);
}

void drawReadyScreen() {
  frame.setTextDatum(MC_DATUM);
  frame.setTextSize(2);
  const float screenAx = filteredAccelY;
  const float screenAy = -filteredAccelX;
  const float tiltX = fmaxf(-1.0f, fminf(1.0f, screenAx));
  const float tiltY = fmaxf(-1.0f, fminf(1.0f, screenAy));
  const int textX = static_cast<int>(lroundf(120.0f + tiltX * 6.0f));
  const int textOffsetY = static_cast<int>(lroundf(tiltY * 6.0f));
  const uint16_t readyGreen = frame.color565(0, 230, 118);
  const uint16_t cyan = frame.color565(0, 240, 255);
  const uint16_t red = frame.color565(255, 55, 55);
  const char* words[] = {"READY", "FOR", "ADVENTURE"};
  const uint16_t colors[] = {readyGreen, cyan, red};
  const int textY[] = {72, 101, 130};
  for (size_t index = 0; index < 3; ++index) {
    frame.setTextColor(colors[index], 0x0000);
    frame.drawString(words[index], textX - 1, textY[index] + textOffsetY);
    frame.drawString(words[index], textX, textY[index] + textOffsetY);
    frame.drawString(words[index], textX + 1, textY[index] + textOffsetY);
  }

  const uint32_t elapsed = millis() - startupStartedAtMs;
  const float progress = constrain(
      static_cast<float>(elapsed) / kReadyArrowRiseDurationMs, 0.0f, 1.0f);
  const float easedProgress = progress * progress * (3.0f - 2.0f * progress);
  const int arrowCenterX = static_cast<int>(lroundf(120.0f + tiltX * 13.0f));
  const int arrowCenterY = static_cast<int>(
      lroundf(260.0f + (185.0f - 260.0f) * easedProgress + tiltY * 13.0f));
  drawNavigationArrow(arrowCenterX, arrowCenterY);

  constexpr float rimRadius = 110.0f;
  const int dotX = static_cast<int>(lroundf(120.0f + rimRadius * cosf(dotAngle)));
  const int dotY = static_cast<int>(lroundf(120.0f + rimRadius * sinf(dotAngle)));
  frame.fillCircle(dotX, dotY, 6, frame.color565(255, 45, 45));
  frame.fillCircle(dotX - 2, dotY - 2, 2, frame.color565(255, 190, 190));
  frame.setTextDatum(TL_DATUM);
}

void drawLeanAngleMode() {
  const uint16_t track = frame.color565(42, 48, 56);
  const float magnitude = fabsf(leanAngleDegrees);
  const uint16_t leanColor = magnitude > 35.0f
      ? frame.color565(255, 35, 35)
      : magnitude > 20.0f ? frame.color565(255, 175, 0)
                          : frame.color565(0, 230, 118);
  constexpr float radius = 105.0f;
  for (int angle = -55; angle < 55; ++angle) {
    const float firstRadians = angle * 3.14159265f / 180.0f;
    const float secondRadians = (angle + 1) * 3.14159265f / 180.0f;
    const int x0 = static_cast<int>(lroundf(120.0f + radius * sinf(firstRadians)));
    const int y0 = static_cast<int>(lroundf(120.0f - radius * cosf(firstRadians)));
    const int x1 = static_cast<int>(lroundf(120.0f + radius * sinf(secondRadians)));
    const int y1 = static_cast<int>(lroundf(120.0f - radius * cosf(secondRadians)));
    frame.drawWideLine(x0, y0, x1, y1, 5.0f, track);
  }

  const float endAngle = constrain(leanAngleDegrees, -55.0f, 55.0f);
  const int direction = endAngle < 0.0f ? -1 : 1;
  for (float angle = 0.0f; direction * angle < direction * endAngle;
       angle += direction) {
    const float nextAngle = direction * (fabsf(angle) + 1.0f);
    const float firstRadians = angle * 3.14159265f / 180.0f;
    const float secondRadians = nextAngle * 3.14159265f / 180.0f;
    const int x0 = static_cast<int>(lroundf(120.0f + radius * sinf(firstRadians)));
    const int y0 = static_cast<int>(lroundf(120.0f - radius * cosf(firstRadians)));
    const int x1 = static_cast<int>(lroundf(120.0f + radius * sinf(secondRadians)));
    const int y1 = static_cast<int>(lroundf(120.0f - radius * cosf(secondRadians)));
    frame.drawWideLine(x0, y0, x1, y1, 5.0f, leanColor);
  }

  for (int tick = -50; tick <= 50; tick += 10) {
    const float radians = tick * 3.14159265f / 180.0f;
    const int x0 = static_cast<int>(lroundf(120.0f + 99.0f * sinf(radians)));
    const int y0 = static_cast<int>(lroundf(120.0f - 99.0f * cosf(radians)));
    const int x1 = static_cast<int>(lroundf(120.0f + 111.0f * sinf(radians)));
    const int y1 = static_cast<int>(lroundf(120.0f - 111.0f * cosf(radians)));
    frame.drawLine(x0, y0, x1, y1, 0xFFFF);
  }

  const float leftRadians = -peakLeftLeanDegrees * 3.14159265f / 180.0f;
  const float rightRadians = peakRightLeanDegrees * 3.14159265f / 180.0f;
  frame.fillCircle(
      static_cast<int>(lroundf(120.0f + radius * sinf(leftRadians))),
      static_cast<int>(lroundf(120.0f - radius * cosf(leftRadians))), 4,
      frame.color565(0, 210, 255));
  frame.fillCircle(
      static_cast<int>(lroundf(120.0f + radius * sinf(rightRadians))),
      static_cast<int>(lroundf(120.0f - radius * cosf(rightRadians))), 4,
      frame.color565(0, 210, 255));

  const int displayedAngle = static_cast<int>(lroundf(magnitude));
  char angleText[8];
  snprintf(angleText, sizeof(angleText), "%d%c", displayedAngle, 0xB0);
  frame.setTextDatum(MC_DATUM);
  frame.setTextColor(0xFFFF);
  frame.setTextSize(5);
  frame.drawString(angleText, 119, 110);
  frame.drawString(angleText, 120, 110);
  frame.drawString(angleText, 121, 110);
  frame.setTextColor(leanColor);
  frame.setTextSize(2);
  frame.drawString(
      magnitude < 1.0f ? "UPRIGHT" : (leanAngleDegrees < 0.0f ? "L" : "R"),
      120, 151);
  frame.setTextSize(1);
  frame.setTextColor(0xBDF7);
  char peaks[32];
  snprintf(peaks, sizeof(peaks), "MAX L %.0f   MAX R %.0f",
           peakLeftLeanDegrees, peakRightLeanDegrees);
  frame.drawString(peaks, 120, 193);
  frame.setTextDatum(TL_DATUM);
}

void fitTextToWidth(const char* source, char* output, size_t outputSize,
                    int maxWidth) {
  size_t outputLength = 0;
  const char* cursor = source;
  output[0] = '\0';
  while (*cursor != '\0') {
    const size_t characterLength =
        utf8CharacterLength(static_cast<uint8_t>(*cursor));
    if (outputLength + characterLength + 1 >= outputSize) break;
    memcpy(output + outputLength, cursor, characterLength);
    outputLength += characterLength;
    output[outputLength] = '\0';
    if (frame.textWidth(output) > maxWidth) {
      outputLength -= characterLength;
      output[outputLength] = '\0';
      break;
    }
    cursor += characterLength;
  }

  if (*cursor != '\0') {
    while (outputLength > 0) {
      char candidate[kMaxPayloadBytes + 1];
      memcpy(candidate, output, outputLength + 1);
      strncat(candidate, "...", sizeof(candidate) - strlen(candidate) - 1);
      if (frame.textWidth(candidate) <= maxWidth) {
        strlcpy(output, candidate, outputSize);
        break;
      }
      --outputLength;
      while (outputLength > 0 &&
             (static_cast<uint8_t>(output[outputLength]) & 0xC0) == 0x80) {
        --outputLength;
      }
      output[outputLength] = '\0';
    }
  }
}

void appendEllipsisWithinWidth(char* line, size_t lineSize, int maxWidth) {
  size_t length = strlen(line);
  if (length >= 3 && strcmp(line + length - 3, "...") == 0) {
    line[length - 3] = '\0';
  }
  while (true) {
    char candidate[kMaxPayloadBytes + 1];
    strlcpy(candidate, line, sizeof(candidate));
    strlcat(candidate, "...", sizeof(candidate));
    if (frame.textWidth(candidate) <= maxWidth) {
      strlcat(line, "...", lineSize);
      return;
    }

    length = strlen(line);
    if (length == 0) return;
    size_t lastCharacter = length - 1;
    while (lastCharacter > 0 &&
           (static_cast<uint8_t>(line[lastCharacter]) & 0xC0) == 0x80) {
      --lastCharacter;
    }
    line[lastCharacter] = '\0';
  }
}

bool wrapDestination(const char* destination, int textSize, bool allowTruncation,
                     char lines[3][kMaxPayloadBytes + 1]) {
  memset(lines, 0, 3 * (kMaxPayloadBytes + 1));
  frame.setTextSize(textSize);
  char source[kMaxPayloadBytes + 1];
  strlcpy(source, destination, sizeof(source));
  int lineIndex = 0;
  char* word = strtok(source, " ");
  while (word != nullptr) {
    char candidate[kMaxPayloadBytes + 1];
    strlcpy(candidate, lines[lineIndex], sizeof(candidate));
    if (candidate[0] != '\0') strlcat(candidate, " ", sizeof(candidate));
    strlcat(candidate, word, sizeof(candidate));
    if (frame.textWidth(candidate) <= 170) {
      strlcpy(lines[lineIndex], candidate, sizeof(lines[lineIndex]));
    } else {
      if (lineIndex == 2) {
        if (!allowTruncation) return false;
        appendEllipsisWithinWidth(lines[lineIndex], sizeof(lines[lineIndex]), 170);
        return true;
      }
      ++lineIndex;
      fitTextToWidth(word, lines[lineIndex], sizeof(lines[lineIndex]), 170);
      if (!allowTruncation && strcmp(lines[lineIndex], word) != 0) return false;
      if (strcmp(lines[lineIndex], word) != 0) return true;
    }
    word = strtok(nullptr, " ");
  }
  if (lines[0][0] == '\0') strlcpy(lines[0], "Destination", sizeof(lines[0]));
  return true;
}

void drawArrivalScreen() {
  constexpr uint16_t green = 0x07E0;
  frame.drawWideLine(100, 63, 113, 76, 6.0f, green);
  frame.drawWideLine(113, 76, 141, 47, 6.0f, green);

  frame.setTextDatum(MC_DATUM);
  frame.setTextSize(2);
  frame.setTextColor(0xFFFF, 0x0000);
  frame.drawString("Arrived at", 120, 103);

  frame.setTextColor(0x07FF, 0x0000);
  char lines[3][kMaxPayloadBytes + 1] = {};
  int textSize = 2;
  if (!wrapDestination(route.label, textSize, false, lines)) {
    textSize = 1;
    wrapDestination(route.label, textSize, true, lines);
  }
  frame.setTextSize(textSize);
  const int lineSpacing = textSize == 2 ? 22 : 15;
  const int firstLineY = 137;
  for (int line = 0; line < 3 && lines[line][0] != '\0'; ++line) {
    frame.drawString(lines[line], 120, firstLineY + line * lineSpacing);
  }
  frame.setTextDatum(TL_DATUM);
}

void drawPlaceBanner() {
  if (shadeOpen) return;
  const uint32_t now = millis();
  const bool infoVisible =
      static_cast<int32_t>(infoOverlayVisibleUntilMs - now) > 0;
  const bool placeVisible =
      static_cast<int32_t>(placeBannerVisibleUntilMs - now) > 0;
  if (!infoVisible && !placeVisible) {
    return;
  }

  if (currentPlaceName[0] != '\0') {
    frame.fillRoundRect(10, 106, 96, 28, 8, 0x0841);
    frame.drawRoundRect(10, 106, 96, 28, 8, 0x07FF);
    frame.setTextSize(1);
    frame.setTextColor(0xFFFF, 0x0841);
    char visibleName[kMaxPayloadBytes + 1];
    fitTextToWidth(currentPlaceName, visibleName, sizeof(visibleName), 80);
    frame.drawString(visibleName, 17, 116);
  }

  if (infoVisible) {
    const char* remDistText = route.remainingDistance[0] == '\0'
        ? "--"
        : route.remainingDistance;
    frame.setTextSize(2);
    const int distW = frame.textWidth(remDistText);
    const int distH = frame.fontHeight();
    frame.setTextSize(1);
    const int subW = frame.textWidth("to go");
    const int subH = frame.fontHeight();
    const int padX = 10;
    const int pillW = (distW > subW ? distW : subW) + padX * 2;
    const int pillH = distH + subH + 14;
    const int pillRight = 226;
    const int pillX = pillRight - pillW;
    const int pillY = 120 - pillH / 2;
    const int centerX = pillX + pillW / 2;

    frame.fillRoundRect(pillX, pillY, pillW, pillH, 8, 0x0841);
    frame.drawRoundRect(pillX, pillY, pillW, pillH, 8, 0x07FF);
    frame.setTextDatum(MC_DATUM);
    frame.setTextSize(2);
    frame.setTextColor(0xFFFF, 0x0841);
    frame.drawString(remDistText, centerX, pillY + 7 + distH / 2);
    frame.setTextSize(1);
    frame.setTextColor(0xBDF7, 0x0841);
    frame.drawString("to go", centerX, pillY + 7 + distH + subH / 2);
    frame.setTextDatum(TL_DATUM);
  }
}

void drawBrightnessShade() {
  if (!shadeOpen) return;
  constexpr uint16_t panel = 0x0841;
  const uint16_t cyan = frame.color565(0, 240, 255);
  frame.fillCircle(120, 88, 88, panel);

  frame.drawCircle(82, 48, 8, 0xFFFF);
  for (int angle = 0; angle < 360; angle += 45) {
    const float radians = angle * 3.14159265f / 180.0f;
    const int x0 = 82 + static_cast<int>(lroundf(12.0f * cosf(radians)));
    const int y0 = 48 + static_cast<int>(lroundf(12.0f * sinf(radians)));
    const int x1 = 82 + static_cast<int>(lroundf(17.0f * cosf(radians)));
    const int y1 = 48 + static_cast<int>(lroundf(17.0f * sinf(radians)));
    frame.drawLine(x0, y0, x1, y1, 0xFFFF);
  }
  frame.setTextDatum(MC_DATUM);
  frame.setTextSize(2);
  frame.setTextColor(0xFFFF);
  char percentage[8];
  snprintf(percentage, sizeof(percentage), "%u%%",
           static_cast<unsigned int>(shadeBrightnessPercent));
  frame.drawString(percentage, 137, 48);

  const uint16_t track = frame.color565(45, 50, 58);
  frame.fillRoundRect(42, 78, 156, 26, 13, track);
  const int thumbX = map(shadeBrightnessPercent, 15, 100, 42, 198);
  const int fillWidth = constrain(thumbX - 42, 0, 156);
  if (fillWidth > 0) {
    frame.fillRoundRect(42, 78, fillWidth, 26, 13, cyan);
  }
  frame.fillCircle(thumbX, 91, 12, 0xFFFF);
  frame.fillRoundRect(102, 118, 36, 4, 2, 0xBDF7);
  frame.setTextDatum(TL_DATUM);
}

void drawSlightTurnFlashBorder() {
  if (!flashBorderOn) return;
  const uint16_t red = frame.color565(255, 25, 25);
  for (int radius = 116; radius <= 120; ++radius) {
    frame.drawCircle(120, 120, radius, red);
  }
}

void drawProgressRing() {
  if (!isActiveNavigation() || !progressRingEnabled ||
      route.progressPct == 0) {
    return;
  }
  const float sweepDegrees = route.progressPct * 3.6f;
  const int steps = static_cast<int>(ceilf(sweepDegrees));
  for (int radius = 117; radius <= 119; ++radius) {
    int previousX = 120;
    int previousY = 120 + radius;
    for (int step = 1; step <= steps; ++step) {
      const float angle = 90.0f + sweepDegrees * step / steps;
      const float radians = angle * 3.14159265f / 180.0f;
      const int x = static_cast<int>(lroundf(120.0f + radius * cosf(radians)));
      const int y = static_cast<int>(lroundf(120.0f + radius * sinf(radians)));
      frame.drawLine(previousX, previousY, x, y, 0xFFFF);
      previousX = x;
      previousY = y;
    }
  }
}

void drawReroutingPulse(uint32_t now) {
  if (!isActiveNavigation() || !route.rerouting) return;
  const float phase = now * 0.004f;
  const float brightness = 0.30f + 0.70f * (0.5f + 0.5f * sinf(phase));
  const uint16_t amber = frame.color565(
      static_cast<uint8_t>(255.0f * brightness),
      static_cast<uint8_t>(175.0f * brightness), 0);
  for (int radius = 116; radius <= 120; ++radius) {
    frame.drawCircle(120, 120, radius, amber);
  }
}

void drawEtaPanel(uint32_t now) {
  if (rainLockEnabled || !isActiveNavigation() ||
      static_cast<int32_t>(etaPanelVisibleUntilMs - now) <= 0) {
    return;
  }
  const uint16_t cyan = frame.color565(0, 225, 255);
  frame.fillRoundRect(30, 71, 180, 104, 16, 0x0841);
  frame.drawRoundRect(30, 71, 180, 104, 16, cyan);
  frame.setTextDatum(MC_DATUM);
  frame.setTextColor(0xFFFF, 0x0841);
  frame.setTextSize(2);
  char etaLine[32];
  snprintf(etaLine, sizeof(etaLine), "ETA %s",
           route.eta[0] == '\0' ? "--" : route.eta);
  frame.drawString(etaLine, 120, 103);
  frame.setTextColor(cyan, 0x0841);
  frame.setTextSize(1);
  char progressText[32];
  snprintf(progressText, sizeof(progressText), "%u%% completed",
           static_cast<unsigned int>(route.progressPct));
  frame.drawString(progressText, 120, 128);
  frame.drawRoundRect(52, 144, 136, 10, 5, 0xFFFF);
  const int fillWidth = static_cast<int>(
      (132.0f * route.progressPct) / 100.0f);
  if (fillWidth > 0) {
    frame.fillRoundRect(54, 146, fillWidth, 6, 3, cyan);
  }
  frame.setTextDatum(TL_DATUM);
}

bool isNavigationStale(uint32_t now) {
  return isActiveNavigation() &&
      (!bleConnected ||
       (now > lastNavPacketMs &&
        (now - lastNavPacketMs) > kStaleNavTimeoutMs));
}

void drawReconnectIndicator(uint32_t now) {
  if (!isNavigationStale(now)) {
    return;
  }
  const uint16_t amber = frame.color565(255, 175, 0);
  frame.fillRoundRect(55, 174, 130, 26, 8, 0x0841);
  frame.drawRoundRect(55, 174, 130, 26, 8, amber);
  frame.setTextDatum(MC_DATUM);
  frame.setTextSize(1);
  frame.setTextColor(0xFFFF, 0x0841);
  frame.drawString("RECONNECTING...", 120, 187);
  frame.setTextDatum(TL_DATUM);
}

void drawFrame() {
  frame.fillScreen(0x0000);
  frame.setClipRect(0, 0, 240, 240);

  if (displayMode == MODE_IDLE) {
    drawReadyScreen();
  } else if (displayMode == MODE_LEAN_ANGLE) {
    if (rainLockEnabled) {
      drawReadyScreen();
    } else {
      drawLeanAngleMode();
    }
  } else if (route.arrow[0] == 'F') {
    drawArrivalScreen();
  } else {
    frame.setClipRect(0, 68, 240, 240);
    drawSideRoadStubs();
    drawSmoothRoute();

    if (route.pointCount > 0) {
      const RoutePoint& finish = route.points[route.pointCount - 1];
      drawNavigationArrow(120, 185);
      frame.fillCircle(finish.x, finish.y, 7, 0xF800);
    }

    frame.setClipRect(0, 0, 240, 240);
    drawArrow(route.arrow);
    frame.setTextSize(2);
    frame.setTextColor(0xFFFF, 0x0000);
    const int distanceX =
        (240 - static_cast<int>(frame.textWidth(route.distance))) / 2;
    frame.drawString(route.distance, distanceX, 62);
  }
  if (displayMode == MODE_NAVIGATION) drawPlaceBanner();

  const uint32_t now = millis();
  drawBrightnessShade();
  drawEtaPanel(now);
  drawReconnectIndicator(now);
  drawProgressRing();
  drawReroutingPulse(now);
  drawSlightTurnFlashBorder();
  frame.pushSprite(0, 0);
}

void renderFrame() {
  ++frameRequestSeq;
}

void updateSlightTurnFlashAnimation(uint32_t now) {
  if (static_cast<int32_t>(flashUntilMs - now) > 0) {
    if (now - lastFlashToggleAtMs >= kSlightTurnFlashIntervalMs) {
      lastFlashToggleAtMs = now;
      flashBorderOn = !flashBorderOn;
      renderFrame();
    }
  } else if (flashBorderOn) {
    flashBorderOn = false;
    renderFrame();
  }
}

class RouteCharacteristicCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* characteristic) override {
    const std::string value = characteristic->getValue();
    if (value.empty() || value.size() > kMaxPayloadBytes ||
        value.find('\0') != std::string::npos) {
      return;
    }

    portENTER_CRITICAL(&payloadMux);
    memcpy(rxBuffer, value.data(), value.size());
    rxBuffer[value.size()] = '\0';
    rxLength = value.size();
    ++rxPacketSeq;
    portEXIT_CRITICAL(&payloadMux);
  }
};

class RouteServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer* server,
                 ble_gap_conn_desc* desc) override {
    bleConnected = true;
    if (desc != nullptr) {
      server->updateConnParams(desc->conn_handle, 12, 24, 0, 400);
    }
  }

  void onDisconnect(NimBLEServer* server) override {
    (void)server;
    bleConnected = false;
    NimBLEDevice::startAdvertising();
  }
};

void initializeBle() {
  NimBLEDevice::init(kDeviceName);
  NimBLEDevice::setMTU(512);
  NimBLEDevice::setSecurityAuth(false, false, false);

  NimBLEServer* server = NimBLEDevice::createServer();
  server->setCallbacks(new RouteServerCallbacks());

  NimBLEService* service = server->createService(kServiceUuid);
  NimBLECharacteristic* routeCharacteristic =
      service->createCharacteristic(
          kRouteCharacteristicUuid,
          NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
  routeCharacteristic->setCallbacks(new RouteCharacteristicCallbacks());
  service->start();

  NimBLEAdvertising* advertising = NimBLEDevice::getAdvertising();
  advertising->setName(kDeviceName);
  advertising->addServiceUUID(kServiceUuid);
  advertising->setScanResponse(true);
  advertising->start();
}

void initializeTouch() {
  pinMode(kTouchResetPin, OUTPUT);
  digitalWrite(kTouchResetPin, LOW);
  delay(5);
  digitalWrite(kTouchResetPin, HIGH);
  delay(50);
  pinMode(kTouchInterruptPin, INPUT_PULLUP);
  Wire.begin(kTouchSdaPin, kTouchSclPin, 400000);
  Wire.setTimeOut(15);
  touchIrq = digitalRead(kTouchInterruptPin) == LOW;
  attachInterrupt(
      digitalPinToInterrupt(kTouchInterruptPin), onTouchISR, FALLING);
}

struct TouchSample {
  uint8_t fingerCount;
  int x;
  int y;
};

bool readTouchSample(TouchSample& sample) {
  Wire.beginTransmission(kTouchAddress);
  Wire.write(0x02);
  if (Wire.endTransmission() != 0) return false;
  const uint8_t received = Wire.requestFrom(
      static_cast<uint8_t>(kTouchAddress), static_cast<uint8_t>(6));
  if (received != 6) return false;
  uint8_t data[6] = {};
  for (size_t index = 0; index < sizeof(data); ++index) {
    const int value = Wire.read();
    if (value < 0) return false;
    data[index] = static_cast<uint8_t>(value);
  }
  sample.fingerCount = data[0] & 0x0F;
  sample.x = ((data[1] & 0x0F) << 8) | data[2];
  sample.y = ((data[3] & 0x0F) << 8) | data[4];
  return true;
}

bool readImuRegisters(uint8_t address, uint8_t registerAddress,
                     uint8_t* output, size_t outputLength) {
  Wire.beginTransmission(address);
  Wire.write(registerAddress);
  if (Wire.endTransmission(false) != 0) return false;
  const uint8_t received = Wire.requestFrom(
      address, static_cast<uint8_t>(outputLength));
  if (received != outputLength) return false;
  for (size_t index = 0; index < outputLength; ++index) {
    const int value = Wire.read();
    if (value < 0) return false;
    output[index] = static_cast<uint8_t>(value);
  }
  return true;
}

bool writeImuRegister(uint8_t registerAddress, uint8_t value) {
  Wire.beginTransmission(imuAddress);
  Wire.write(registerAddress);
  Wire.write(value);
  return Wire.endTransmission() == 0;
}

bool initializeImu() {
  constexpr uint8_t addresses[] = {kImuAddressHigh, kImuAddressLow};
  bool found = false;
  for (const uint8_t address : addresses) {
    uint8_t chipId = 0;
    if (readImuRegisters(address, kImuWhoAmIRegister, &chipId, 1) &&
        chipId == 0x05) {
      imuAddress = address;
      found = true;
      break;
    }
  }
  if (!found) {
    Serial.println("QMI8658 not found; startup gravity marker will stay fixed");
    return false;
  }

  if (!writeImuRegister(kImuControl1Register, 0x40) ||
      !writeImuRegister(kImuAccelControlRegister, 0x15) ||
      !writeImuRegister(kImuGyroControlRegister, 0x55) ||
      !writeImuRegister(kImuSensorEnableRegister, 0x03)) {
    Serial.println("QMI8658 initialization failed; gravity marker will stay fixed");
    return false;
  }
  Serial.printf("QMI8658 initialized at 0x%02X\n", imuAddress);
  return true;
}

void updateIdleMotion() {
  if (!imuAvailable) return;
  uint8_t data[12] = {};
  if (!readImuRegisters(imuAddress, kImuAccelDataRegister, data,
                        sizeof(data))) {
    return;
  }

  const int16_t rawX = static_cast<int16_t>(
      static_cast<uint16_t>(data[0]) |
      (static_cast<uint16_t>(data[1]) << 8));
  const int16_t rawY = static_cast<int16_t>(
      static_cast<uint16_t>(data[2]) |
      (static_cast<uint16_t>(data[3]) << 8));
  const int16_t rawGyroZ = static_cast<int16_t>(
      static_cast<uint16_t>(data[10]) |
      (static_cast<uint16_t>(data[11]) << 8));
  const float accelX = rawX / kImuAccelScaleLsbPerG;
  const float accelY = rawY / kImuAccelScaleLsbPerG;
  if (!accelFilterInitialized) {
    filteredAccelX = accelX;
    filteredAccelY = accelY;
    accelFilterInitialized = true;
  } else {
    constexpr float filterAlpha = 0.2f;
    filteredAccelX += (accelX - filteredAccelX) * filterAlpha;
    filteredAccelY += (accelY - filteredAccelY) * filterAlpha;
  }

  const float screenAx = filteredAccelY;
  const float screenAy = -filteredAccelX;
  const uint32_t now = millis();
  float dt = static_cast<float>(now - lastImuMs) / 1000.0f;
  dt = constrain(dt, 0.001f, 0.05f);
  lastImuMs = now;

  const float accelLeanDeg =
      atan2f(screenAx, fabsf(screenAy) + 0.001f) * 57.29578f;
  latestAccelLeanDegrees = accelLeanDeg * LEAN_DIR_SIGN;
  latestScreenAy = screenAy;

  if (displayMode == MODE_LEAN_ANGLE && !rainLockEnabled) {
    const float rawGyroRollDps =
        static_cast<float>(rawGyroZ) / kImuGyroScaleLsbPerDps;
    if (leanCalibrationSamples < 20) {
      const float sampleCount =
          static_cast<float>(leanCalibrationSamples + 1);
      gzBias += (rawGyroRollDps - gzBias) / sampleCount;
      if (screenAy > 0.25f) {
        const float zeroSampleCount =
            static_cast<float>(leanZeroCalibrationSamples + 1);
        leanZeroOffset +=
            (latestAccelLeanDegrees - leanZeroOffset) / zeroSampleCount;
        if (leanZeroCalibrationSamples < UINT8_MAX) {
          ++leanZeroCalibrationSamples;
        }
      }
      ++leanCalibrationSamples;
    }

    const float gyroRollDps =
        (rawGyroRollDps - gzBias) * LEAN_DIR_SIGN;
    const float gyroPredictedLean = fusedLeanDegrees + gyroRollDps * dt;
    if (screenAy > 0.25f) {
      const float correctedAccelLean =
          latestAccelLeanDegrees - leanZeroOffset;
      fusedLeanDegrees =
          0.90f * gyroPredictedLean + 0.10f * correctedAccelLean;
    } else {
      fusedLeanDegrees = gyroPredictedLean;
    }
    fusedLeanDegrees = constrain(fusedLeanDegrees, -60.0f, 60.0f);
    if (fabsf(fusedLeanDegrees) < 1.5f) fusedLeanDegrees = 0.0f;
    leanAngleDegrees += (fusedLeanDegrees - leanAngleDegrees) * 0.25f;
    if (fabsf(leanAngleDegrees) < 1.5f) leanAngleDegrees = 0.0f;
    leanAngleDegrees = constrain(leanAngleDegrees, -60.0f, 60.0f);
    if (leanAngleDegrees < 0.0f) {
      peakLeftLeanDegrees =
          fmaxf(peakLeftLeanDegrees, fabsf(leanAngleDegrees));
    } else {
      peakRightLeanDegrees = fmaxf(peakRightLeanDegrees, leanAngleDegrees);
    }
  }

  const float gravityAngle = atan2f(screenAy, screenAx);
  const float gravityMagnitude = hypotf(screenAx, screenAy);
  const float acceleration =
      22.0f * gravityMagnitude * sinf(gravityAngle - dotAngle);
  dotVelocity = (dotVelocity + acceleration * dt) * powf(0.12f, dt);
  dotAngle = fmodf(dotAngle + dotVelocity * dt, 2.0f * PI);
}

bool validTouchCoordinates(const TouchSample& sample) {
  return sample.x < 240 && sample.y < 240;
}

void openBrightnessShade(uint32_t now) {
  if (shadeOpen) return;
  shadeOpen = true;
  shadeOpenedAtMs = now;
  shadeVisibleUntilMs = now + kShadeIdleTimeoutMs;
  renderFrame();
}

void closeBrightnessShade() {
  shadeOpen = false;
  shadeVisibleUntilMs = 0;
  renderFrame();
}

void updateBrightnessFromTouch(int x, uint32_t now) {
  const uint8_t newPercent = static_cast<uint8_t>(
      map(constrain(x, 42, 198), 42, 198, 15, 100));
  shadeVisibleUntilMs = now + kShadeIdleTimeoutMs;
  if (newPercent == shadeBrightnessPercent) return;
  shadeBrightnessPercent = newPercent;
  display.setBrightness(map(shadeBrightnessPercent, 15, 100, 35, 255));
  renderFrame();
}

void enterLeanAngleMode() {
  displayMode = MODE_LEAN_ANGLE;
  leanCalibrationSamples = 0;
  leanZeroCalibrationSamples = 0;
  gzBias = 0.0f;
  leanZeroOffset = 0.0f;
  fusedLeanDegrees = 0.0f;
  leanAngleDegrees = 0.0f;
  peakLeftLeanDegrees = 0.0f;
  peakRightLeanDegrees = 0.0f;
  lastImuMs = millis();
}

void handleTouchRelease(uint32_t now) {
  const int movementX = lastX - startX;
  const int movementY = lastY - startY;
  const float totalMovement =
      hypotf(static_cast<float>(movementX), static_cast<float>(movementY));
  const int deltaY = lastY - startY;
  const bool cleanTap =
      validSampleCount >= 1 && totalMovement < 22.0f &&
      now - touchStartedAtMs < kMaximumTapDurationMs;
  const bool consumedGesture = swipeConsumed;
  const bool startedInShade = touchStartedInShade;
  const bool startedInEtaPanel = touchStartedInEtaPanel;
  touchIsDown = false;
  validSampleCount = 0;
  touchStartedInShade = false;
  touchStartedInEtaPanel = false;

  if (shadeOpen) {
    if (!startedInShade || now - shadeOpenedAtMs < kShadeOpenGuardMs) return;
    if (deltaY <= -35 || (cleanTap && lastY > 135)) {
      closeBrightnessShade();
    }
    return;
  }

  if (startedInShade || startedInEtaPanel || consumedGesture || !cleanTap ||
      now - touchStartedAtMs >= kMaximumTapDurationMs ||
      (lastPlaceTapAtMs != 0 &&
       now - lastPlaceTapAtMs < kTouchDebounceMs)) {
    return;
  }
  if (displayMode == MODE_LEAN_ANGLE && !rainLockEnabled) {
    peakLeftLeanDegrees = 0.0f;
    peakRightLeanDegrees = 0.0f;
    leanZeroOffset =
        latestScreenAy > 0.25f ? latestAccelLeanDegrees : 0.0f;
    fusedLeanDegrees = 0.0f;
    leanAngleDegrees = 0.0f;
    leanCalibrationSamples = 20;
    leanZeroCalibrationSamples = 20;
    lastPlaceTapAtMs = now;
    renderFrame();
  } else if (displayMode == MODE_NAVIGATION && !rainLockEnabled &&
             !shadeOpen &&
             static_cast<int32_t>(etaPanelVisibleUntilMs - now) <= 0) {
    lastPlaceTapAtMs = now;
    infoOverlayVisibleUntilMs = now + 5000;
    if (currentPlaceName[0] != '\0') {
      placeBannerVisibleUntilMs = now + 5000;
    }
    renderFrame();
  }
}

void pollTouch() {
  if (rainLockEnabled) {
    touchIsDown = false;
    touchIrq = false;
    validSampleCount = 0;
    touchStartedInShade = false;
    touchStartedInEtaPanel = false;
    return;
  }
  const bool irqTriggered = touchIrq;
  if (!irqTriggered && !touchIsDown) return;
  const uint32_t now = millis();
  if (!irqTriggered && now - lastTouchPollMs < kTouchPollIntervalMs) return;
  lastTouchPollMs = now;
  touchIrq = false;

  TouchSample sample = {};
  if (!readTouchSample(sample)) {
    touchIsDown = false;
    validSampleCount = 0;
    touchStartedInShade = false;
    touchStartedInEtaPanel = false;
    return;
  }
  const bool touching = sample.fingerCount == 1 &&
      validTouchCoordinates(sample);

  if (touching) {
    if (!touchIsDown) {
      touchIsDown = true;
      startX = sample.x;
      startY = sample.y;
      lastX = sample.x;
      lastY = sample.y;
      validSampleCount = 1;
      swipeConsumed = false;
      touchStartedAtMs = now;
      touchStartedInShade = shadeOpen;
      touchStartedInEtaPanel =
          static_cast<int32_t>(etaPanelVisibleUntilMs - now) > 0;
    } else {
      if (validSampleCount < UINT8_MAX) ++validSampleCount;
      lastX = sample.x;
      lastY = sample.y;
    }

    const int dy = sample.y - startY;
    const int dx = abs(sample.x - startX);
    const int horizontalDelta = startX - sample.x;
    const int verticalDelta = abs(sample.y - startY);
    const bool rightToLeft = validSampleCount >= 3 && startX >= 155 &&
        horizontalDelta >= 45 &&
        horizontalDelta > verticalDelta * 1.5f;
    const bool leftToRight = validSampleCount >= 3 && startX <= 85 &&
        -horizontalDelta >= 45 &&
        -horizontalDelta > verticalDelta * 1.5f;

    if (!swipeConsumed &&
        ((displayMode == MODE_LEAN_ANGLE &&
          (rightToLeft || leftToRight)) ||
         (displayMode == MODE_IDLE && rightToLeft))) {
      if (displayMode == MODE_LEAN_ANGLE) {
        displayMode = MODE_IDLE;
      } else {
        enterLeanAngleMode();
      }
      swipeConsumed = true;
      renderFrame();
    } else if (!swipeConsumed && isActiveNavigation() && !shadeOpen &&
               (rightToLeft || leftToRight)) {
      if (static_cast<int32_t>(etaPanelVisibleUntilMs - now) > 0) {
        etaPanelVisibleUntilMs = 0;
      } else if (rightToLeft) {
        etaPanelVisibleUntilMs = now + 3000;
      }
      swipeConsumed = true;
      renderFrame();
    }

    if (!shadeOpen && !swipeConsumed && validSampleCount >= 3 &&
        startY <= 55 && dy >= 45 && dy > dx * 1.5f) {
      openBrightnessShade(now);
      swipeConsumed = true;
    }
    if (shadeOpen) {
      shadeVisibleUntilMs = now + kShadeIdleTimeoutMs;
      if (sample.y >= 78 && sample.y <= 104) {
        updateBrightnessFromTouch(sample.x, now);
      }
    }
    return;
  }

  if (!touching && touchIsDown) {
    handleTouchRelease(now);
  }
}

void applyDisplayConfig(bool rainLock, bool progressRing) {
  const bool rainLockJustEnabled = !rainLockEnabled && rainLock;
  rainLockEnabled = rainLock;
  progressRingEnabled = progressRing;
  if (rainLockJustEnabled) {
    shadeOpen = false;
    shadeVisibleUntilMs = 0;
    infoOverlayVisibleUntilMs = 0;
    etaPanelVisibleUntilMs = 0;
    touchIsDown = false;
    validSampleCount = 0;
    touchStartedInShade = false;
    touchStartedInEtaPanel = false;
  }
  renderFrame();
}

bool handleControlPacket(const char* packet, size_t length) {
  if (length == 4 && memcmp(packet, "IDLE", 4) == 0) {
    displayMode = MODE_IDLE;
    route = {};
    currentPlaceName[0] = '\0';
    placeBannerVisibleUntilMs = 0;
    infoOverlayVisibleUntilMs = 0;
    etaPanelVisibleUntilMs = 0;
    shadeOpen = false;
    shadeVisibleUntilMs = 0;
    touchIsDown = false;
    validSampleCount = 0;
    swipeConsumed = false;
    touchStartedInShade = false;
    touchStartedInEtaPanel = false;
    flashUntilMs = 0;
    lastFlashToggleAtMs = 0;
    flashBorderOn = false;
    flashedOnAppear = false;
    flashedAt100m = false;
    lastNavPacketMs = 0;
    lastRenderedStaleState = false;
    renderFrame();
    return true;
  }

  if (length >= 3 && memcmp(packet, "CFG", 3) == 0) {
    if (length != 9 || memcmp(packet, "CFG|R", 5) != 0 ||
        (packet[5] != '0' && packet[5] != '1') || packet[6] != '|' ||
        packet[7] != 'P' || (packet[8] != '0' && packet[8] != '1')) {
      return true;
    }
    applyDisplayConfig(packet[5] == '1', packet[8] == '1');
    return true;
  }
  return false;
}

}  // namespace

void setup() {
  Serial.begin(115200);

  display.init();
  display.setBrightness(255);
  frame.setColorDepth(16);
  frame.setPsram(true);
  if (frame.createSprite(240, 240) == nullptr) {
    Serial.println("Fatal: could not allocate the display sprite in PSRAM");
    while (true) {
      delay(1000);
    }
  }

  initializeTouch();
  imuAvailable = initializeImu();
  startupStartedAtMs = millis();
  lastReadyFrameAtMs = startupStartedAtMs;
  lastImuMs = startupStartedAtMs;
  renderFrame();
  initializeBle();
}

void loop() {
  pollTouch();

  static uint32_t parsedPacketSeq = 0;
  static uint32_t renderedPacketSeq = 0;
  static uint32_t renderedFrameRequestSeq = 0;

  char activeBuffer[kMaxPayloadBytes + 1] = {};
  size_t packetLength = 0;
  bool hasPacket = false;
  uint32_t currentPacketSeq = 0;

  portENTER_CRITICAL(&payloadMux);
  currentPacketSeq = rxPacketSeq;
  if (currentPacketSeq != parsedPacketSeq) {
    packetLength = rxLength;
    memcpy(activeBuffer, rxBuffer, packetLength + 1);
    parsedPacketSeq = currentPacketSeq;
    hasPacket = true;
  }
  portEXIT_CRITICAL(&payloadMux);

  const uint32_t now = millis();
  if (hasPacket) {
    lastNavPacketMs = now;
    RouteData parsed = {};
    if (handleControlPacket(activeBuffer, packetLength)) {
      // Control packets are consumed without entering route parsing.
    } else if (parsePacket(activeBuffer, packetLength, parsed)) {
      if (bleConnected) {
        updateSlightTurnFlash(parsed, now);
        displayMode = MODE_NAVIGATION;
        if (!parsed.hasMeta) {
          parsed.progressRingEnabled = progressRingEnabled;
        }
        if (parsed.arrow[0] != 'F' && parsed.label[0] != '\0' &&
            strcmp(parsed.label, currentPlaceName) != 0) {
          strlcpy(currentPlaceName, parsed.label, sizeof(currentPlaceName));
          placeBannerVisibleUntilMs = now + 5000;
        }
        route = parsed;
        if (parsed.hasMeta &&
            (parsed.rainLockEnabled != rainLockEnabled ||
             parsed.progressRingEnabled != progressRingEnabled)) {
          applyDisplayConfig(
              parsed.rainLockEnabled, parsed.progressRingEnabled);
        }
      }
    }
    renderFrame();
  }

  if (placeBannerVisibleUntilMs != 0 &&
      static_cast<int32_t>(placeBannerVisibleUntilMs - now) <= 0) {
    placeBannerVisibleUntilMs = 0;
    renderFrame();
  }

  if (infoOverlayVisibleUntilMs != 0 &&
      static_cast<int32_t>(infoOverlayVisibleUntilMs - now) <= 0) {
    infoOverlayVisibleUntilMs = 0;
    renderFrame();
  }

  if (etaPanelVisibleUntilMs != 0 &&
      static_cast<int32_t>(etaPanelVisibleUntilMs - now) <= 0) {
    etaPanelVisibleUntilMs = 0;
    renderFrame();
  }

  if (shadeOpen &&
      static_cast<int32_t>(now - shadeVisibleUntilMs) >= 0) {
    shadeOpen = false;
    shadeVisibleUntilMs = 0;
    renderFrame();
  }

  const bool staleNavigation = isNavigationStale(now);
  const bool staleStateChanged =
      staleNavigation != lastRenderedStaleState ||
      bleConnected != lastRenderedBleConnected;
  if (staleStateChanged) {
    lastRenderedStaleState = staleNavigation;
    lastRenderedBleConnected = bleConnected;
    renderFrame();
  }

  updateSlightTurnFlashAnimation(now);
  if (displayMode != MODE_NAVIGATION &&
      now - lastReadyFrameAtMs >= kReadyFrameIntervalMs) {
    updateIdleMotion();
    lastReadyFrameAtMs = now;
  } else if (isActiveNavigation() && route.rerouting &&
             now - lastDynamicFrameAtMs >= kReadyFrameIntervalMs) {
    lastDynamicFrameAtMs = now;
  }

  const bool tapPillActive =
      static_cast<int32_t>(placeBannerVisibleUntilMs - now) > 0 ||
      static_cast<int32_t>(infoOverlayVisibleUntilMs - now) > 0;
  const bool etaPanelActive =
      static_cast<int32_t>(etaPanelVisibleUntilMs - now) > 0;
  const bool redFlashActive =
      flashBorderOn || static_cast<int32_t>(flashUntilMs - now) > 0;
  const bool amberPulseActive =
      isActiveNavigation() && route.rerouting;
  const bool animationNeedsTick =
      redFlashActive || amberPulseActive || tapPillActive ||
      etaPanelActive || shadeOpen || displayMode == MODE_LEAN_ANGLE ||
      displayMode == MODE_IDLE;
  const bool frameNeeded =
      renderedPacketSeq != parsedPacketSeq ||
      renderedFrameRequestSeq != frameRequestSeq ||
      animationNeedsTick || staleStateChanged;
  if (frameNeeded && now - lastDrawMs >= kMinDrawIntervalMs) {
    drawFrame();
    lastDrawMs = millis();
    renderedPacketSeq = parsedPacketSeq;
    renderedFrameRequestSeq = frameRequestSeq;
  }
}
