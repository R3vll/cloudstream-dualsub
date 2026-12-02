/* Minimal custom Cast receiver for CloudStream.
 *
 * This is scaffolding only: it starts a standard CAF receiver so the app can
 * be pointed at it once it is registered (see README.md). It deliberately
 * changes no playback behaviour yet — media still loads exactly as the
 * default receiver would load it — so switching the receiver ID on is safe
 * to test. On-TV source/subtitle switching is a follow-up.
 */
(function () {
    'use strict';

    var context = cast.framework.CastReceiverContext.getInstance();
    var playerManager = context.getPlayerManager();

    // Log loads so cast failures on the TV can be diagnosed from a remote
    // debugger (chrome://inspect) instead of guessing on the phone.
    playerManager.setMessageInterceptor(
        cast.framework.messages.MessageType.LOAD,
        function (loadRequestData) {
            // eslint-disable-next-line no-console
            console.log('[CloudStream receiver] LOAD', loadRequestData.media &&
                loadRequestData.media.contentId);
            return loadRequestData;
        }
    );

    var playbackConfig = new cast.framework.PlaybackConfig();
    // The phone proxy serves video over plain HTTP on the LAN; the receiver
    // must not block mixed content for those URLs.
    playbackConfig.manifestRequestHandler = function (requestInfo) {
        return requestInfo;
    };

    context.start({ playbackConfig: playbackConfig });
})();
