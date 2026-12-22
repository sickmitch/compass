# ADR 0036: dead-reckon the navigation puck continuously between fixes

Status: accepted. Amends the prediction bounds of
[ADR 0032](0032-visual-navigation-motion.md); the display clock, route-indexed
pose and authority boundaries of ADR 0032 still apply.

## Context

ADR 0032 bounded extrapolation to 800 ms and 30 m and braked the puck towards
that bound. The service requests fixes every 500 ms, but most phones deliver
GNSS at 1 Hz regardless. Between 1 Hz fixes the puck reached its bound after
about 0.7 s, decelerated, waited, and then caught up when the next fix arrived.
Drivers saw stop-and-go motion. In addition, network fixes were interleaved
with GNSS fixes during navigation and pulled the matched position back and
forth.

## Decision

- The display pose dead-reckons from the latest matched fix at its measured
  speed: `estimate = fix distance + speed × age`. The puck runs at the smoothed
  speed and steers towards that estimate with a 0.9 s correction time. It
  therefore keeps moving across fix arrivals instead of waiting for them.
- Measured speed blends 30 % of the observed route progress between fixes into
  the GNSS speed, so systematic disagreement between ground speed and route
  length does not produce a periodic correction.
- Dead reckoning lasts up to 3 s and 120 m after the last fix, shortened in
  proportion to poor horizontal accuracy. A brake of 40 m/s² tapers motion
  towards that bound; it does not engage at a 1 Hz cadence or after a single
  missed fix at urban or extra-urban speeds.
- The puck moves forward only. When a fix lands behind it, the puck slows down
  until the estimate catches up. It reverses only for corrections larger than
  20 m. Beyond 250 m it snaps, as before. When the vehicle brakes and the puck
  is past the bound, it decelerates instead of halting in one frame.
- The navigation service ignores network fixes while a GNSS fix has arrived
  in the last 4 s. Network fixes are used only when GNSS has gone quiet.

## Consequences

Motion is continuous at 1 Hz and across occasional missed fixes. A display
lead of up to 3 s is possible after GNSS loss. GPS-loss, off-route, rerouting
and stop phases still freeze the pose. The display pose is still never written
to the navigation engine. Free driving without a route keeps its own puck
motion.
