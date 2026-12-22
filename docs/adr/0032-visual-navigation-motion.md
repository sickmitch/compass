# ADR 0032: drive the navigation camera and puck from a display clock

Status: accepted; prediction bounds amended by
[ADR 0036](0036-continuous-dead-reckoning-puck.md).

Use a Choreographer callback for routed navigation, with a frame budget of
about 16.7 ms on a 60 Hz display. Each accepted matched fix supplies a segment,
progress and speed. Index the route geometry once off the UI thread, sample the
display pose by distance along the route, and use that pose for both the follow
camera and the existing puck at its existing screen anchor. A short display
delay absorbs variations in fix cadence. Smooth speed, progress, heading, zoom
and pitch independently. Accuracy influences the prediction horizon and
stationary deadband. Extrapolation is bounded to 800 ms and 30 m from the last
accepted fix.

GPS loss, off-route detection, rerouting and navigation stops suspend
prediction. Replacing the geometry initializes the display position from the
new matched fix. In free and overview modes MapLibre controls the camera and
the puck is projected against it. Pinch zoom keeps its manual override in follow
mode. The display callback runs only while visible and while the pose needs an
update. The map projects the puck in a native viewport overlay, drawn above the
map's own symbols. Route and callout GeoJSON still follow navigation state at
their existing update cadence.

GPS sampling remains at 500 ms. The display pose is never written to
NavigationEngine. Route progress, matching, estimated arrivals, speech, camera
enforcement warnings and reroute decisions continue to use authoritative
navigation state. Free driving without a route retains its own puck motion.
