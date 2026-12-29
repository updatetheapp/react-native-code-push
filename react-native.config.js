module.exports = {
    dependency: {
        platforms: {
            android: {
                // The Gradle project of the library. The folder above it is only for work on the library itself.
                sourceDir: "./android/app",
                packageInstance:
                    "new CodePush(getResources().getString(R.string.CodePushDeploymentKey), getApplicationContext(), BuildConfig.DEBUG)"
            }
        }
    }
};
