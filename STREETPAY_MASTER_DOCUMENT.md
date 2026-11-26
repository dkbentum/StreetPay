# STREETPAY: COMPREHENSIVE TECHNICAL DISSERTATION
**An Automated Fintech Logistics & IoT Control Ecosystem**

---

## 1. ACADEMIC OVERVIEW
StreetPay is a multi-tier software and hardware solution designed to solve the problem of manual financial tracking in high-volume mobile money environments. This document provides a deep technical analysis of the Android engineering, data extraction algorithms, and IoT communication protocols used in the system.

---

## 2. ANDROID ARCHITECTURE & DEVELOPMENT (The Hub)

### A. The Development Environment
StreetPay was engineered using **Android Studio**, which leverages the **IntelliJ platform**.
- **Build System**: Uses **Gradle (Kotlin DSL)** to manage external dependencies (Room, MediaPipe, CameraX) and compile-time configurations.
- **Manifest Orchestration**: The `AndroidManifest.xml` acts as the system contract, declaring hardware requirements (`USB Host`, `Bluetooth LE`) and sensitive system permissions (`RECEIVE_SMS`, `READ_SMS`).

### B. UI Engineering (Jetpack Compose)
We moved away from legacy XML Views to **Jetpack Compose**, a declarative UI toolkit.
- **Declarative Paradigm**: Instead of imperative screen updates, we describe the UI as a function of state. When the `TransactionViewModel` updates, the UI automatically **Recomposes**.
- **Navigation Graph**: A `NavHost` manages the transitions between the **Transaction List**, **Analytics**, and **Settings** screens, maintaining a back-stack for seamless UX.
- **Custom Components**: The `SwipeableTransactionCard` utilizes the **Modifier system** and **Animatable API** to provide gesture-based "seen" toggling with hardware-accelerated animations.

### C. Backend Architecture (MVVM & Room)
The app follows the **Model-View-ViewModel (MVVM)** design pattern to ensure a "Separation of Concerns."
- **ViewModel**: Acts as the single source of truth for the UI. It uses **Coroutines** and **StateFlow** to handle asynchronous data streams from both the SMS database and the hardware controllers.
- **Room Persistence**: An abstraction layer over **SQLite**. It ensures **ACID compliance** (Atomicity, Consistency, Isolation, Durability) for transaction data, allowing for complex queries (e.g., Daily Analytics) to be executed in milliseconds.

---

## 3. FINTECH DATA EXTRACTION (The Parser)

The "Brain" of the app is the **SmsParser**, which converts unstructured human-readable SMS logs into structured data entities using **Regular Expressions (Regex)**.

### A. Pattern Recognition Algorithms
The parser uses the `java.util.regex` library to scan for specific tokens.

**MTN Pattern (Example):**
`"Payment received for GHS ([\\d,.]+) from (.+?) Current Balance: GHS ([\\d,.]+)"`
- **Group 1**: Captures the floating-point Amount.
- **Group 2**: Performs a "non-greedy" scan to capture the full Name string.
- **Group 3**: Captures the updated Account Balance.

### B. Tokenization & Validation
Once a match is found, the system performs **Post-Processing**:
- **String Sanitation**: Removes comma separators from currency strings for safe double-precision math.
- **ID Validation**: Checks the bit-length and numeric consistency of the Transaction ID to filter out marketing or phishing messages.

---

## 4. IOT & COMMUNICATION PROTOCOLS (The Remote)

StreetPay supports a hybrid connectivity model (USB, Bluetooth, WiFi) to ensure zero-latency control in any environment.

### A. WiFi (UDP Datagrams)
The system implements a **Connectionless Listener** on Port 4210.
- **Protocol**: **UDP (User Datagram Protocol)** is chosen over TCP because it minimizes the overhead of handshakes, ensuring that a button press on the hardware moves the selection on the phone in less than 50 milliseconds.
- **Socket Programming**: A background `listenJob` runs in a dedicated **IO Coroutine**, waiting for incoming byte packets and emitting them as string commands.

### B. Bluetooth Low Energy (BLE)
- **GATT Server**: The ESP32-C3 acts as a GATT Server providing a **Nordic UART Service (NUS)**.
- **Handshake Logic**: The app implements `BluetoothGattCallback` to discover services and enable **Notifications** on the TX Characteristic. This allows the ESP32 to "Push" data to the phone only when a button is pressed, saving battery life.

---

## 5. EMBEDDED FIRMWARE & LOGIC (ESP32-C3)

The firmware is written in **C++** and focuses on high-precision input handling.

### A. State-Based Input Logic
Instead of simple high/low checks, the ESP32 uses a **Timing State Machine**:
1. **Debouncing**: A 50ms lock-out timer filters out physical electrical noise from the metal button contacts.
2. **Action Fusion**:
   - **Press -> Timer Start**: The system records the exact millisecond a button is touched.
   - **Release < 1s**: Emits the `SEEN` command.
   - **Hold > 1s**: Instantly emits the `UNSEEN` command and sets a `triggered` flag to prevent duplicate actions.

---

## 6. PRODUCTION FIRMWARE CODE
*Full source code for the ESP32-C3 WiFi Controller.*

```cpp
#include <WiFi.h>
#include <WiFiUdp.h>

const char* ssid = "YOUR_HOTSPOT_NAME";
const char* password = "YOUR_HOTSPOT_PASSWORD";
const char* udpAddress = "192.168.x.x"; 
const int udpPort = 4210;

const int PIN_NEXT = 3;
const int PIN_PREV = 4;
const int PIN_SEEN = 1;

WiFiUDP udp;

struct Button {
    int pin;
    const char* name;
    bool last;
    unsigned long start;
    bool triggered;
};

Button bNext = {PIN_NEXT, "NEXT", HIGH, 0, false};
Button bPrev = {PIN_PREV, "PREV", HIGH, 0, false};
Button bSeen = {PIN_SEEN, "SEEN", HIGH, 0, false};

void send(const char* c) {
    udp.beginPacket(udpAddress, udpPort);
    udp.print(c);
    udp.print("\n");
    udp.endPacket();
}

void setup() {
    Serial.begin(115200);
    pinMode(PIN_NEXT, INPUT_PULLUP);
    pinMode(PIN_PREV, INPUT_PULLUP);
    pinMode(PIN_SEEN, INPUT_PULLUP);
    WiFi.begin(ssid, password);
    while (WiFi.status() != WL_CONNECTED) delay(500);
    udp.begin(udpPort);
}

void check(Button &b) {
    bool cur = digitalRead(b.pin);
    if (cur != b.last) {
        delay(50); // Hardware Debounce
        if (cur == LOW) { b.start = millis(); b.triggered = false; }
        else { if (!b.triggered) send(b.name); }
        b.last = cur;
    }
    if (cur == LOW && !b.triggered && (strcmp(b.name, "SEEN") == 0)) {
        if (millis() - b.start > 1000) { // Long Press Detection
            send("UNSEEN");
            b.triggered = true;
        }
    }
}

void loop() {
    check(bNext); check(bPrev); check(bSeen);
}
```

---

## 7. HARDWARE ASSEMBLY GUIDE
- **MCU**: ESP32-C3 (Small Form Factor).
- **Power**: 3.7V LiPo Battery with TP4056 charging module.
- **Buttons**: Tactile Switches connected to pins 3, 4, and 1.
- **Enclosure**: Custom 3D-printed PLA shell designed for ergonomic hand-held control.

---

## 8. CONCLUSION
StreetPay demonstrates a complete full-stack engineering lifecycle: from raw electrical signals and wireless packet transmission to advanced string parsing and modern mobile UI design. It represents a robust solution for digitizing and controlling financial workflows in real-time.
