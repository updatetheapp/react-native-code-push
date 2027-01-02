#import "CodePush.h"

@implementation CodePushDownloadHandler {
    // Header chars used to determine if the file is a zip.
    char _header[4];

    BOOL _isContentFound;
    BOOL _isWebPage;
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
            [self.outputFileStream close];
            [connection cancel];
            self.failCallback([self transportErrorWithMessage:[NSString stringWithFormat: @"Received %ld response from %@", (long)statusCode, [self addressWithoutQuery:self.downloadUrl]]]);
            return;
        }
    }
    
    self.expectedContentLength = response.expectedContentLength;
    [self.outputFileStream open];
}

- (void)connection:(NSURLConnection *)connection didReceiveData:(NSData *)data {
    NSError *reason = nil;
    if (self.canContinue && !self.canContinue(&reason)) {
        [self.outputFileStream close];
        [connection cancel];
        self.failCallback(reason);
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
            [self.outputFileStream close];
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
    [self.outputFileStream close];
    // React Native gives the userInfo to JavaScript, and the system writes the whole address into it, more than once.
    NSString *address = error.userInfo[NSURLErrorFailingURLStringErrorKey] ?: self.downloadUrl;
    self.failCallback([NSError errorWithDomain:error.domain
                                          code:error.code
                                      userInfo:@{ NSLocalizedDescriptionKey: error.localizedDescription,
                                                  NSURLErrorFailingURLStringErrorKey: [self addressWithoutQuery:address] }]);
}

- (void)connectionDidFinishLoading:(NSURLConnection *)connection {
    [self.outputFileStream close];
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
