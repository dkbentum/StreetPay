# StreetPay USSD Automation Handoff

## What This Program Actually Does

StreetPay does not use a backend API to send money. It automates the phone's native MTN MoMo USSD dialog on Android.

The flow starts when the app builds a `PaymentRequest(number, amount, reference, pin)` and calls `PaymentCoordinator.startPayment(...)`. That method:

1. Saves a fresh USSD session in shared preferences.
2. Dials `*170#` with `Intent.ACTION_CALL`.
3. Relies on `UssdService`, an Android `AccessibilityService`, to watch the carrier USSD dialog and respond to each prompt.

The important architectural idea is this:

- `PaymentCoordinator` starts the call.
- `UssdSessionStore` persists the current USSD state.
- `UssdPromptParser` reads the visible USSD dialog from the accessibility node tree.
- `UssdFlowEngine` decides the next action from the current state plus the visible prompt text.
- `UssdService` executes that action by filling the input field and tapping the positive button.

## Operational Requirements

The implementation depends on Android, not a server:

- `CALL_PHONE` permission must be granted.
- The custom accessibility service `UssdService` must be enabled in Android Accessibility Settings.
- The app only proceeds if the accessibility service is enabled; otherwise it sends the user to accessibility settings.
- The service ignores accessibility events coming from the StreetPay app itself and only reacts to external windows, which is how it avoids automating its own UI.

## Real End-To-End Flow

This is the exact transfer path encoded in `UssdFlowEngine`:

1. Dial `*170#`.
2. Wait for the MTN MoMo main menu.
3. If the prompt text contains markers like `transfer money`, `send money`, `financial services`, `momo user`, `my wallet`, or `cash out`, submit `1`.
4. Wait for the transfer destination menu.
5. If the prompt contains markers like `momo user`, `other network`, `bank account`, `favorite`, or `favourite`, submit `1`.
6. Wait for recipient number entry.
7. If the prompt contains markers like `enter number`, `phone number`, `mobile number`, `recipient number`, `momo number`, or `account number`, submit the recipient number from the original request.
8. Wait for recipient number confirmation.
9. If the prompt contains markers like `confirm number`, `re-enter number`, `enter number again`, `confirm recipient number`, `confirm momo number`, or `confirm account number`, submit the same recipient number again.
10. Wait for amount entry.
11. If the prompt contains markers like `enter amount`, `amount`, or `how much`, submit the amount.
12. Wait for reference entry.
13. If the prompt contains markers like `reference`, `reason`, `remark`, or `description`, submit the reference.
14. Wait for the transfer summary screen.
15. When the prompt includes summary markers like `transfer to`, `for ghs`, `enter # for next`, or `with reference`, the code extracts the recipient name using the regex `transfer to (name) for GHS`.
16. At this point the automation deliberately pauses and shows its own full-screen accessibility overlay with:
    - the extracted recipient name
    - the raw summary prompt
    - `Cancel` and `Proceed` buttons
17. If the user taps `Proceed`, the state moves to `WAITING_TRANSFER_SUMMARY_CONTINUE` and the app submits `#`.
18. Then it waits for the PIN prompt.
19. If the prompt contains markers like `enter pin`, `wallet pin`, `momo pin`, or `pin`, submit the stored MoMo PIN.
20. Then it waits for confirmation.
21. If the prompt contains markers like `confirm`, `press 1 to confirm`, `are you sure`, `fee`, `charges`, or `send to`, submit `1`.
22. Then it waits for the final result.
23. If the final prompt looks successful and there is a positive button, tap it.
24. Otherwise, complete the session and stop after a short delay.

## Important Truth About "Worked Perfectly On Its Own"

The flow is mostly autonomous after kickoff, but not fully autonomous.

It automatically handles:

- dialing `*170#`
- reading each USSD prompt
- matching prompt text to the correct state
- entering recipient number, amount, reference, PIN, and confirmation value
- clicking the dialog positive button
- persisting state across accessibility events
- detecting likely success and failure prompts

It does not fully run on its own because it intentionally requires one human checkpoint:

- on the transfer summary screen, it stops and asks the user to verify the extracted recipient name before continuing

That human approval is a safety feature, not a bug.

## How The Automation Avoids Double Actions

The code has two anti-repeat guards:

1. A throttle: it will not act again if less than 900 ms has passed since the last action.
2. A prompt-signature guard: it stores a signature of the current visible prompt and waits for the prompt to change before acting again.

The prompt signature is built from:

- normalized visible message text
- whether an input field exists
- normalized positive button label
- package name

This is why the service does not keep retyping into the same unchanged USSD screen.

## How It Reads The USSD Dialog

`UssdPromptParser` looks for:

- `android:id/message` for the prompt body
- `android:id/edit` or any editable `EditText`-like node for input
- `android:id/button1` or clickable buttons labeled `send`, `ok`, `yes`, `reply`, or `next` for the positive action

If `android:id/message` is missing, it falls back to collecting visible text from the accessibility tree.

## Success And Failure Rules

Failure is detected early if the prompt contains any of:

- `failed`
- `failure`
- `cancelled`
- `declined`
- `invalid`
- `timed out`
- `not allowed`
- `insufficient`

Success is detected when the final prompt contains any of:

- `successful`
- `success`
- `completed`
- `processing`
- `transaction id`
- `approved`

If success is detected and a positive button exists, the service taps it and marks the flow complete.

## Session State Machine

The persisted USSD states are:

- `LAUNCHING`
- `WAITING_MAIN_MENU`
- `WAITING_TRANSFER_DESTINATION`
- `WAITING_RECIPIENT_NUMBER`
- `WAITING_RECIPIENT_NUMBER_CONFIRMATION`
- `WAITING_AMOUNT`
- `WAITING_REFERENCE`
- `WAITING_TRANSFER_SUMMARY`
- `WAITING_RECIPIENT_APPROVAL`
- `WAITING_TRANSFER_SUMMARY_CONTINUE`
- `WAITING_PIN`
- `WAITING_CONFIRMATION`
- `WAITING_FINAL_RESULT`
- `COMPLETED`
- `FAILED`

The normal happy path is:

`WAITING_MAIN_MENU -> WAITING_TRANSFER_DESTINATION -> WAITING_RECIPIENT_NUMBER -> WAITING_RECIPIENT_NUMBER_CONFIRMATION -> WAITING_AMOUNT -> WAITING_REFERENCE -> WAITING_TRANSFER_SUMMARY -> WAITING_RECIPIENT_APPROVAL -> WAITING_TRANSFER_SUMMARY_CONTINUE -> WAITING_PIN -> WAITING_CONFIRMATION -> WAITING_FINAL_RESULT -> COMPLETED`

## Cancellation Behavior

If the user cancels at the recipient approval overlay, the service:

1. Clears the session.
2. Tries to click a dismiss button such as `android:id/button2`.
3. Falls back to global back actions if needed.

## What Another AI Agent Must Preserve

If you give this to another coding agent, it must preserve these behaviors:

- The app must still initiate payment by dialing `*170#`.
- USSD automation must remain accessibility-driven.
- Session state must remain persisted between accessibility events.
- The engine must remain state-based, not just prompt-text-based.
- The anti-repeat throttle and prompt-signature guard must remain.
- The transfer summary recipient extraction and approval overlay must remain.
- The flow must still submit `1` for main menu, `1` for transfer destination, the number twice, amount, reference, `#`, PIN, and final `1`.
- Failure detection and graceful teardown must remain.
- The service must avoid acting on the StreetPay app's own UI.

## Ready-To-Paste Prompt For Another AI Coding Agent

Use this prompt:

```text
You are working on an Android app called StreetPay. Before making any changes, preserve the existing USSD automation architecture and behavior exactly unless I explicitly ask for a behavior change.

Here is how the current USSD flow works:

1. Payment starts from a PaymentRequest with four fields: number, amount, reference, and pin.
2. The app starts a USSD session by saving the request and dialing *170# with Intent.ACTION_CALL.
3. A custom AccessibilityService named UssdService listens to TYPE_WINDOW_STATE_CHANGED and TYPE_WINDOW_CONTENT_CHANGED events from external windows.
4. The service parses the current USSD dialog by reading the accessibility node tree:
   - message text from android:id/message, with a visible-text fallback
   - input field from android:id/edit or any editable/EditText-like node
   - positive button from android:id/button1 or clickable buttons labeled send/ok/yes/reply/next
5. The service hands the parsed prompt to a state machine called UssdFlowEngine.
6. The state machine is not generic chat logic. It is an explicit MTN MoMo transfer flow with these states:
   WAITING_MAIN_MENU
   WAITING_TRANSFER_DESTINATION
   WAITING_RECIPIENT_NUMBER
   WAITING_RECIPIENT_NUMBER_CONFIRMATION
   WAITING_AMOUNT
   WAITING_REFERENCE
   WAITING_TRANSFER_SUMMARY
   WAITING_RECIPIENT_APPROVAL
   WAITING_TRANSFER_SUMMARY_CONTINUE
   WAITING_PIN
   WAITING_CONFIRMATION
   WAITING_FINAL_RESULT
   COMPLETED
   FAILED
7. The expected happy path is:
   - main menu -> submit "1"
   - transfer destination -> submit "1"
   - recipient number -> submit request.number
   - recipient number confirmation -> submit request.number again
   - amount -> submit request.amount
   - reference -> submit request.reference
   - transfer summary -> extract recipient name from "Transfer to <name> for GHS ..."
   - pause for a manual recipient approval overlay
   - after approval -> submit "#"
   - pin -> submit request.pin
   - confirmation -> submit "1"
   - final result -> detect success or failure and close cleanly
8. The flow uses prompt markers to recognize each stage. Preserve this concept even if you improve the matching.
9. The service must never repeatedly act on the same unchanged screen. Preserve:
   - an action throttle of about 900 ms
   - a prompt signature / prompt-change guard
10. The transfer summary approval overlay is intentional and must remain unless I explicitly ask to remove it.
11. Failure detection currently looks for strings like failed, failure, cancelled, declined, invalid, timed out, not allowed, and insufficient.
12. Success detection currently looks for strings like successful, success, completed, processing, transaction id, and approved.
13. The service must ignore the StreetPay app's own package and only automate the external USSD dialog.
14. If you refactor, keep the responsibilities separated:
   - session persistence in UssdSessionStore
   - prompt parsing in UssdPromptParser
   - decision logic in UssdFlowEngine
   - accessibility execution in UssdService
   - dialing kickoff in PaymentCoordinator

Important constraint:
Do not replace this with a server-side integration or a fake abstraction. This feature works by automating Android's real USSD dialog through AccessibilityService.

When modifying this feature, first inspect:
- PaymentCoordinator.kt
- UssdSessionStore.kt
- UssdPromptParser.kt
- UssdFlowEngine.kt
- UssdService.kt
- UssdFlowEngineTest.kt

Before coding, summarize how your planned change will preserve the current USSD behavior and safety checks.
```

## Source Files To Review First

- `app/src/main/java/com/example/streetpay/PaymentCoordinator.kt`
- `app/src/main/java/com/example/streetpay/UssdSessionStore.kt`
- `app/src/main/java/com/example/streetpay/UssdPromptParser.kt`
- `app/src/main/java/com/example/streetpay/UssdFlowEngine.kt`
- `app/src/main/java/com/example/streetpay/UssdService.kt`
- `app/src/test/java/com/example/streetpay/UssdFlowEngineTest.kt`
- `app/src/main/java/com/example/streetpay/MainActivity.kt`
- `app/src/main/AndroidManifest.xml`
- `app/src/main/res/xml/ussd_service_config.xml`
