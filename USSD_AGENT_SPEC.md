# USSD Automation Technical Spec

## Objective

Implement Android USSD automation that drives the real carrier USSD dialog using `AccessibilityService`, not a backend API.

## Core Architecture

Implement these components and responsibilities:

- `PaymentCoordinator`
  - Accepts a `PaymentRequest(number, amount, reference, pin)`.
  - Persists a fresh session before dialing.
  - Dials `*170#` using `Intent.ACTION_CALL`.
  - Clears session state if dialing fails.

- `UssdSessionStore`
  - Persists active session state in local storage (`SharedPreferences` is sufficient).
  - Must store:
    - request.number
    - request.amount
    - request.reference
    - request.pin
    - current state
    - `isActive`
    - `awaitingPromptChange`
    - `lastPromptSignature`
    - `lastActionAt`
    - `recipientName`
    - `resultMessage`
    - `failureReason`

- `UssdPromptParser`
  - Reads the current USSD dialog from the accessibility node tree.
  - Must detect:
    - message text
    - input field presence
    - positive action button
  - Preferred lookup rules:
    - message node: `android:id/message`
    - input node: `android:id/edit`, else first editable / `EditText`-like node
    - positive button: `android:id/button1`, else clickable button labeled `send`, `ok`, `yes`, `reply`, or `next`
  - If message node is missing, collect visible text from the node tree.

- `UssdFlowEngine`
  - Pure decision engine.
  - Input:
    - persisted session
    - parsed prompt snapshot
  - Output:
    - `Submit(value)`
    - `RequestRecipientApproval(recipientName, prompt)`
    - `TapPositive(finalMessage)`
    - `Complete(finalMessage)`
    - `Fail(reason)`
    - `None`

- `UssdService`
  - Android `AccessibilityService`.
  - Listens to:
    - `TYPE_WINDOW_STATE_CHANGED`
    - `TYPE_WINDOW_CONTENT_CHANGED`
  - Ignores events from the app's own package.
  - Parses the active external window.
  - Calls `UssdFlowEngine.nextAction(...)`.
  - Executes actions by:
    - setting text in the USSD input field
    - clicking the positive button
    - showing recipient approval overlay
    - finalizing or failing the session

## Required Android Setup

- Permission: `android.permission.CALL_PHONE`
- Register `AccessibilityService` in `AndroidManifest.xml`
- Accessibility config must include:
  - `typeWindowStateChanged|typeWindowContentChanged`
  - `flagIncludeNotImportantViews`
  - `flagReportViewIds`
  - `flagRetrieveInteractiveWindows`
  - `canRetrieveWindowContent="true"`

## Required Data Models

```kotlin
data class PaymentRequest(
    val number: String,
    val amount: String,
    val reference: String,
    val pin: String
)
```

Persisted session states:

```text
LAUNCHING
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
```

Prompt snapshot fields:

- `message`
- `hasInputField`
- `positiveButtonLabel`
- `packageName`
- `className`
- `normalizedMessage`
- `signature`

## Prompt Signature Rules

Build a stable prompt signature from:

- normalized message text
- input-field presence
- normalized positive-button label
- package name

Use normalization:

- lowercase
- collapse whitespace
- trim

## Anti-Repeat Guards

Must preserve both guards:

1. Action throttle:
   - do not take a new action if less than about `900 ms` has elapsed since the previous action
2. Prompt-change guard:
   - if `awaitingPromptChange == true` and current prompt signature equals `lastPromptSignature`, do nothing

## State Machine

Happy-path transition sequence:

```text
WAITING_MAIN_MENU
-> WAITING_TRANSFER_DESTINATION
-> WAITING_RECIPIENT_NUMBER
-> WAITING_RECIPIENT_NUMBER_CONFIRMATION
-> WAITING_AMOUNT
-> WAITING_REFERENCE
-> WAITING_TRANSFER_SUMMARY
-> WAITING_RECIPIENT_APPROVAL
-> WAITING_TRANSFER_SUMMARY_CONTINUE
-> WAITING_PIN
-> WAITING_CONFIRMATION
-> WAITING_FINAL_RESULT
-> COMPLETED
```

## MTN USSD Decision Logic

Use prompt text markers to recognize each stage.

### 1. Main menu

If prompt has input field and contains any of:

- `transfer money`
- `send money`
- `financial services`
- `momo user`
- `my wallet`
- `cash out`

Action:

- submit `"1"`

### 2. Transfer destination

If prompt has input field and contains any of:

- `momo user`
- `other network`
- `bank account`
- `favorite`
- `favourite`

Action:

- submit `"1"`

### 3. Recipient number

If prompt has input field and contains any of:

- `enter number`
- `phone number`
- `mobile number`
- `recipient number`
- `momo number`
- `account number`

Action:

- submit `request.number`

### 4. Recipient number confirmation

If prompt has input field and contains any of:

- `confirm number`
- `re-enter number`
- `enter number again`
- `confirm recipient number`
- `confirm momo number`
- `confirm account number`

Action:

- submit `request.number` again

### 5. Amount

If prompt has input field and contains any of:

- `enter amount`
- `amount`
- `how much`

Action:

- submit `request.amount`

### 6. Reference

If prompt has input field and contains any of:

- `reference`
- `reason`
- `remark`
- `description`

Action:

- submit `request.reference`

### 7. Transfer summary

If prompt contains summary markers:

- `transfer to`
- `for ghs`
- `enter # for next`
- `with reference`

Extract recipient name from prompt using:

```regex
transfer to\s+(.+?)\s+for\s+ghs\b
```

Regex options:

- ignore case
- dot matches newline

Action:

- if recipient name extracted, return `RequestRecipientApproval(recipientName, prompt)`

### 8. Recipient approval

Do not auto-continue.

Show an accessibility overlay with:

- title
- extracted recipient name
- raw transfer summary prompt
- `Cancel`
- `Proceed`

If user taps `Proceed`:

- move state to `WAITING_TRANSFER_SUMMARY_CONTINUE`
- clear wait flags as needed
- reprocess the current visible USSD prompt

If user taps `Cancel`:

- clear session
- try to dismiss USSD dialog using:
  - `android:id/button2`
  - clickable labels like `cancel`, `dismiss`, `close`, `no`, `exit`, `end`
- if not dismissible, send global back action

### 9. Transfer summary continue

If prompt still matches transfer summary markers and has input field:

- submit `"#"`

### 10. PIN

If prompt has input field and contains any of:

- `enter pin`
- `wallet pin`
- `momo pin`
- `pin`

Action:

- submit `request.pin`

### 11. Confirmation

If prompt has input field and contains any of:

- `confirm`
- `press 1 to confirm`
- `are you sure`
- `fee`
- `charges`
- `send to`

Action:

- submit `"1"`

### 12. Final result

If prompt has no input field:

- if prompt looks successful:
  - if positive button exists, tap it
  - else complete session
- else if positive button exists and prompt is non-blank:
  - tap it
- else:
  - wait

## Success/Failure Detection

Failure markers:

- `failed`
- `failure`
- `cancelled`
- `declined`
- `invalid`
- `timed out`
- `not allowed`
- `insufficient`

Success markers:

- `successful`
- `success`
- `completed`
- `processing`
- `transaction id`
- `approved`

If failure markers appear at any stage, return `Fail(promptMessageOrDefaultReason)`.

## Accessibility Execution Rules

To submit a response:

1. Find input node.
2. Find positive button.
3. Set input text via `ACTION_SET_TEXT`.
4. If direct text set fails:
   - focus the input
   - retry `ACTION_SET_TEXT`
5. Delay about `350 ms`.
6. Click the positive button or clickable ancestor.

For click robustness:

- if target node is not clickable, walk up parent chain for up to about 6 levels and click the first clickable ancestor

## Session Updates After Submit

After a successful submit:

- advance to next state
- set `awaitingPromptChange = true`
- set `lastPromptSignature = currentSignature`
- set `lastActionAt = elapsedRealtime()`
- clear `failureReason`

When a new prompt appears:

- if `awaitingPromptChange == true` and new signature differs from `lastPromptSignature`, clear `awaitingPromptChange`

## Completion Rules

On completion:

- persist state as `COMPLETED`
- retain final message if available
- remove approval overlay
- stop/clear session after a short delay, around `3.5 s`

On failure:

- persist state as `FAILED`
- retain failure reason
- remove approval overlay
- stop/clear session after a short delay, around `4 s`

## Non-Negotiable Constraints

- Must automate the real Android USSD dialog via `AccessibilityService`
- Must not replace this with HTTP/API integration
- Must keep state persistence between accessibility events
- Must ignore events from the host app package
- Must preserve throttle and prompt-signature guards
- Must preserve recipient approval checkpoint before submitting `#`

## Ready-To-Paste Agent Prompt

```text
Implement Android USSD automation for a payment app using AccessibilityService, not a backend API.

Architecture requirements:
- PaymentCoordinator: persist session and dial *170# using Intent.ACTION_CALL
- UssdSessionStore: persist request data and all session state in SharedPreferences
- UssdPromptParser: read message text, input field, and positive button from the accessibility tree
- UssdFlowEngine: pure state machine that decides the next action
- UssdService: AccessibilityService that listens to external USSD dialog events and executes actions

PaymentRequest fields:
- number
- amount
- reference
- pin

Persisted session fields:
- request
- state
- isActive
- awaitingPromptChange
- lastPromptSignature
- lastActionAt
- recipientName
- resultMessage
- failureReason

States:
LAUNCHING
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

Prompt parser rules:
- message from android:id/message, fallback to collected visible text
- input from android:id/edit, fallback to editable/EditText-like node
- positive button from android:id/button1, fallback to clickable button labeled send/ok/yes/reply/next

Prompt normalization:
- lowercase
- collapse whitespace
- trim

Prompt signature must combine:
- normalized message
- input presence
- normalized positive button label
- package name

Anti-repeat rules:
- throttle actions to about 900 ms minimum spacing
- if awaitingPromptChange is true and prompt signature has not changed, do nothing

Decision logic:
1. Main menu markers:
   transfer money, send money, financial services, momo user, my wallet, cash out
   -> submit "1"
2. Transfer destination markers:
   momo user, other network, bank account, favorite, favourite
   -> submit "1"
3. Recipient number markers:
   enter number, phone number, mobile number, recipient number, momo number, account number
   -> submit request.number
4. Recipient number confirmation markers:
   confirm number, re-enter number, enter number again, confirm recipient number, confirm momo number, confirm account number
   -> submit request.number again
5. Amount markers:
   enter amount, amount, how much
   -> submit request.amount
6. Reference markers:
   reference, reason, remark, description
   -> submit request.reference
7. Transfer summary markers:
   transfer to, for ghs, enter # for next, with reference
   Extract recipient name with regex:
   transfer to\s+(.+?)\s+for\s+ghs\b
   If extracted, request manual recipient approval instead of auto-continuing
8. After user approval, submit "#"
9. PIN markers:
   enter pin, wallet pin, momo pin, pin
   -> submit request.pin
10. Confirmation markers:
   confirm, press 1 to confirm, are you sure, fee, charges, send to
   -> submit "1"
11. Final result:
   if success markers found and positive button exists, tap positive
   else if success markers found, complete
   else if nonblank prompt with positive button exists, tap positive

Failure markers:
- failed
- failure
- cancelled
- declined
- invalid
- timed out
- not allowed
- insufficient

Success markers:
- successful
- success
- completed
- processing
- transaction id
- approved

Execution rules:
- set input text with ACTION_SET_TEXT
- if it fails, focus input and retry
- wait about 350 ms
- click positive button or clickable ancestor
- when searching for clickable target, walk up parent chain up to about 6 levels

Recipient approval requirement:
- show accessibility overlay with recipient name and raw transfer summary prompt
- Proceed continues to the "#" step
- Cancel dismisses USSD dialog or sends global back actions

Completion/failure behavior:
- persist final state
- remove overlay
- stop and clear session after a short delay

Do not replace the real USSD automation with mocks, APIs, or server calls.
Preserve the recipient approval safety step.
Preserve the state machine and anti-repeat safeguards.
```
