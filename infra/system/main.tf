terraform {
  required_version = ">= 1.11" # write-only arguments keep passwords out of the state
  required_providers {
    aws    = { source = "hashicorp/aws", version = "~> 6.0" }
    random = { source = "hashicorp/random", version = "~> 3.7" }
  }
}

variable "region" {
  type    = string
  default = "us-east-1"
}

variable "my_ip" {
  type        = string
  description = "The only address that can reach the API, which has no login. Example: 203.0.113.7"
  validation {
    condition     = can(cidrhost("${var.my_ip}/32", 0))
    error_message = "Give one IPv4 address without a range."
  }
}

variable "image_tag" {
  type        = string
  description = "Git commit of the images pushed by infra/push-images.sh."
}

provider "aws" {
  region = var.region
  default_tags { tags = { Project = "foms" } }
}

data "aws_availability_zones" "available" { state = "available" }

resource "aws_vpc" "main" {
  cidr_block           = "10.0.0.0/16"
  enable_dns_hostnames = true
}

resource "aws_internet_gateway" "main" { vpc_id = aws_vpc.main.id }

# The services need the internet only to download images and send logs. A public address costs less than a NAT gateway;
# the security groups below block everything that comes in.
resource "aws_subnet" "public" {
  count             = 2
  vpc_id            = aws_vpc.main.id
  cidr_block        = "10.0.${count.index}.0/24"
  availability_zone = data.aws_availability_zones.available.names[count.index]
}

resource "aws_route_table" "public" {
  vpc_id = aws_vpc.main.id
  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.main.id
  }
}

resource "aws_route_table_association" "public" {
  count          = 2
  subnet_id      = aws_subnet.public[count.index].id
  route_table_id = aws_route_table.public.id
}

# No route to the internet. RDS requires two zones even for a single instance.
resource "aws_subnet" "database" {
  count             = 2
  vpc_id            = aws_vpc.main.id
  cidr_block        = "10.0.${count.index + 10}.0/24"
  availability_zone = data.aws_availability_zones.available.names[count.index]
}

# me -> load balancer -> foms -> foms database, Kafka;  settlement -> settlement database, Kafka
locals {
  groups = toset(["load-balancer", "foms", "settlement", "reconcile", "kafka", "foms-database", "settlement-database"])
  allowed = {
    foms-from-load-balancer     = { to = "foms", from = "load-balancer", port = 8080 }
    kafka-from-foms             = { to = "kafka", from = "foms", port = 9092 }
    kafka-from-settlement       = { to = "kafka", from = "settlement", port = 9092 }
    foms-db-from-foms           = { to = "foms-database", from = "foms", port = 5432 }
    foms-db-from-reconcile      = { to = "foms-database", from = "reconcile", port = 5432 }
    settle-db-from-settlement   = { to = "settlement-database", from = "settlement", port = 5432 }
    settlement-db-for-reconcile = { to = "settlement-database", from = "reconcile", port = 5432 }
  }
}

resource "aws_security_group" "this" {
  for_each    = local.groups
  name        = "foms-${each.key}"
  description = "FOMS ${each.key}"
  vpc_id      = aws_vpc.main.id
}

resource "aws_vpc_security_group_ingress_rule" "internal" {
  for_each                     = local.allowed
  security_group_id            = aws_security_group.this[each.value.to].id
  referenced_security_group_id = aws_security_group.this[each.value.from].id
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
}

resource "aws_vpc_security_group_ingress_rule" "me" {
  security_group_id = aws_security_group.this["load-balancer"].id
  cidr_ipv4         = "${var.my_ip}/32"
  ip_protocol       = "tcp"
  from_port         = 80
  to_port           = 80
}

resource "aws_vpc_security_group_egress_rule" "all" {
  for_each          = local.groups
  security_group_id = aws_security_group.this[each.key].id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1"
}
