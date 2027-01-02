#import "CodePush.h"

@implementation CodePushDownloadHandler {
    // Header chars used to determine if the file is a zip.
    char _header[4];

    BOOL _isContentFound;
    BOOL _isWebPage;

    dispatch_source_t _timer;
    uint64_t _lastDataNanos;
}

- (id)init:(NSString *)downloadFilePath
operationQueue:(dispatch_queue_t)operationQueue
progressCallback:(void (^)(long long, long long))progressCallback
doneCallback:(void (^)(BOOL))doneCallback
failCallback:(void (^)(NSError *err))failCallback {
    self.outputFileStream = [NSOutputStream outputStreamToFileAtPath:downloadFilePath
                                                              append:NO];
    self.receivedContentLength = 0;
    self.operationQueue = operationQueue;
    self.progressCallback = progressCallback;
    self.doneCallback = doneCallback;
    self.failCallback = failCallback;
    return self;
}

- (void)download:(NSString *)url {
    self.downloadUrl = url;
    NSURLRequest *request = [NSURLRequest requestWithURL:[NSURL URLWithString:url]
                                             cachePolicy:NSURLRequestUseProtocolCachePolicy
                                         timeoutInterval:60.0];
    NSURLConnection *connection = [[NSURLConnection alloc] initWithRequest:request
                                                                  delegate:self
                                                          startImmediately:NO];
    if ([NSOperationQueue instancesRespondToSelector:@selector(setUnderlyingQueue:)]) {
        NSOperationQueue *delegateQueue = [NSOperationQueue new];
        delegateQueue.underlyingQueue = self.operationQueue;
        [connection setDelegateQueue:delegateQueue];
    } else {
        [connection scheduleInRunLoop:[NSRunLoop mainRunLoop]
                              forMode:NSDefaultRunLoopMode];
    }

    [connection start];
    if (self.canContinue) {
        [self startTimerForConnection:connection];
    }
}

// On the queue of the connection, so nothing arrives at the same time.
- (void)startTimerForConnection:(NSURLConnection *)connection {
    _lastDataNanos = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
    _timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, self.operationQueue);
    uint64_t interval = NSEC_PER_SEC / 2;
    dispatch_source_set_timer(_timer, dispatch_time(DISPATCH_TIME_NOW, interval), interval, interval / 10);
    dispatch_source_set_event_handler(_timer, ^{ [self checkLimitsOfConnection:connection]; });
    dispatch_resume(_timer);
}

// NO after the download was ended.
- (BOOL)checkLimitsOfConnection:(NSURLConnection *)connection {
    NSError *reason = nil;
    BOOL isInTime = !self.canContinue || self.canContinue(&reason);
    if (isInTime && self.maxSecondsWithoutData > 0
        && clock_gettime_nsec_np(CLOCK_UPTIME_RAW) - _lastDataNanos >= self.maxSecondsWithoutData * NSEC_PER_SEC) {
        isInTime = NO;
        reason = [NSError errorWithDomain:NSURLErrorDomain
                                     code:NSURLErrorTimedOut
                                 userInfo:@{ NSLocalizedDescriptionKey: [NSString stringWithFormat:@"Received no data for %.0f seconds from %@", self.maxSecondsWithoutData, [self addressWithoutQuery:self.downloadUrl]] }];
    }
    if (!isInTime) {
        [self end];
        [connection cancel];
        self.failCallback(reason);
    }
    return isInTime;
}

- (void)end {
    if (_timer) {
        // The timer holds this object and the connection.
        dispatch_source_cancel(_timer);
        _timer = nil;
    }
    [self.outputFileStream close];
}

// The query can have a key in it, and apps send the text of an error to their crash reporter.
- (NSString *)addressWithoutQuery:(NSString *)address {
    NSURLComponents *components = [NSURLComponents componentsWithString:address ?: @""];
    components.query = nil;
    components.fragment = nil;
    components.user = nil;
    components.password = nil;
    return components.string ?: @"an address that is not valid";
}

/*
 * The server or the network failed, not the update. This must not be a CodePush error, because
 * those put the update on the list of failed updates, and it would never be downloaded again.
 */
- (NSError *)transportErrorWithMessage:(NSString *)message {
    return [NSError errorWithDomain:NSURLErrorDomain
                               code:NSURLErrorBadServerResponse
                           userInfo:@{ NSLocalizedDescriptionKey: message }];
}

// A bundle cannot start with "<". A web page can have a byte order mark and white space before it.
- (void)lookForWebPage:(NSData *)data {
    const char *bytes = [data bytes];
    for (NSUInteger i = 0; i < [data length] && !_isContentFound; i++) {
        _isContentFound = bytes[i] == 0 || !strchr("\xEF\xBB\xBF \t\r\n\f\v", bytes[i]);
        _isWebPage = bytes[i] == '<';
    }
}

#pragma mark NSURLConnection Delegate Methods

- (NSCachedURLResponse *)connection:(NSURLConnection *)connection
                  willCacheResponse:(NSCachedURLResponse*)cachedResponse {
    // Return nil to indicate not necessary to store a cached response for this connection
    return nil;
}

- (void)connection:(NSURLConnection *)connection didReceiveResponse:(NSURLResponse *)response {
    if ([response isKindOfClass:[NSHTTPURLResponse class]]) {
        NSInteger statusCode = [(NSHTTPURLResponse *)response statusCode];
        if (statusCode != 200) {
            [self end];
            [connection cancel];
            self.failCallback([self transportErrorWithMessage:[NSString stringWithFormat: @"Received %ld response from %@", (long)statusCode, [self addressWithoutQuery:self.downloadUrl]]]);
            return;
        }
    }
    
    _lastDataNanos = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
    self.expectedContentLength = response.expectedContentLength;
    [self.outputFileStream open];
}

- (void)connection:(NSURLConnection *)connection didReceiveData:(NSData *)data {
    _lastDataNanos = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
    if (![self checkLimitsOfConnection:connection]) {
        return;
    }

    if (self.receivedContentLength < 4) {
        for (int i = 0; i < [data length]; i++) {
            int headerOffset = (int)self.receivedContentLength + i;
            if (headerOffset >= 4) {
                break;
            }

            const char *bytes = [data bytes];
            _header[headerOffset] = bytes[i];
        }
    }

    [self lookForWebPage:data];
    self.receivedContentLength = self.receivedContentLength + [data length];

    const uint8_t *bytes = [data bytes];
    NSUInteger bytesWritten = 0;

    // The stream may take only a part of the data at a time.
    while (bytesWritten < [data length]) {
        NSInteger result = [self.outputFileStream write:bytes + bytesWritten
                                              maxLength:[data length] - bytesWritten];
        if (result <= 0) {
            NSError *error = [self.outputFileStream streamError] ?: [NSError errorWithDomain:NSCocoaErrorDomain
                                                                                        code:NSFileWriteUnknownError
                                                                                    userInfo:@{ NSLocalizedDescriptionKey: @"Unable to save the update." }];
            [self end];
            [connection cancel];
            self.failCallback(error);
            return;
        }

        bytesWritten += result;
    }

    self.progressCallback(self.expectedContentLength, self.receivedContentLength);
}

- (void)connection:(NSURLConnection*)connection didFailWithError:(NSError*)error
{
    [self end];
    // React Native gives the userInfo to JavaScript, and the system writes the whole address into it, more than once.
    NSString *address = error.userInfo[NSURLErrorFailingURLStringErrorKey] ?: self.downloadUrl;
    self.failCallback([NSError errorWithDomain:error.domain
                                          code:error.code
                                      userInfo:@{ NSLocalizedDescriptionKey: error.localizedDescription,
                                                  NSURLErrorFailingURLStringErrorKey: [self addressWithoutQuery:address] }]);
}

- (void)connectionDidFinishLoading:(NSURLConnection *)connection {
    [self end];
    if (self.receivedContentLength < 1) {
        self.failCallback([self transportErrorWithMessage:[NSString stringWithFormat:@"Received empty response from %@", [self addressWithoutQuery:self.downloadUrl]]]);
        return;
    }

    if (_isWebPage) {
        self.failCallback([self transportErrorWithMessage:[NSString stringWithFormat:@"Received a web page and not an update from %@", [self addressWithoutQuery:self.downloadUrl]]]);
        return;
    }

    // The length is not compared with expectedContentLength: the connection already fails if the download
    // is cut off, and the length of a compressed response can be unknown or different.
    BOOL isZip = _header[0] == 'P' && _header[1] == 'K' && _header[2] == 3 && _header[3] == 4;
    if (self.doneQueue) {
        void (^doneCallback)(BOOL) = self.doneCallback;
        dispatch_async(self.doneQueue, ^{ doneCallback(isZip); });
        return;
    }
    self.doneCallback(isZip);
}

@end
