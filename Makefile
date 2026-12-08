JAR=target/cgsense-0.1.0-SNAPSHOT-jar-with-dependencies.jar

DISCOVER_ARGS=discover --limit 3
MINE_ARGS=mine-pairs
TEST_ARGS=callgraph-pair --output output/
ARGS=$(TEST_ARGS)

.PHONY: fmt build run test image clean

# Formats the sources with google-java-format so spotless:check passes in CI.
fmt:
	mvn -q spotless:apply

build: fmt
	mvn clean package

run: build
	java -jar $(JAR) $(ARGS)

# Unit tests, end-to-end tests and spotless:check, as CI runs them.
test: fmt
	mvn verify

# The build image callgraph-pair runs each repository in.
image:
	docker build -t cgsense-build .

clean:
	mvn clean
